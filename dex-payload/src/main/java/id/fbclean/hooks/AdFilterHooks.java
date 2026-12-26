package id.fbclean.hooks;

import android.util.Log;

import id.fbclean.NativeBridge;
import id.fbclean.config.ConfigStore;
import id.fbclean.config.ModConfig;
import id.fbclean.dex.DexCacheSchema;
import id.fbclean.filter.FeedFilterEngine;
import id.fbclean.filter.FeedFilterEngine.BlockReason;
import id.fbclean.filter.FeedFilterEngine.Surface;
import id.fbclean.filter.FeedFilterEngine.UnitSignals;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Multi-surface Ad & Feed Filtering Engine for Facebook 590.1.0.55.111 (708120002).
 *
 * Hooks BOTH transport & live-collection/rendering funnels so single-ad edge swaps,
 * disk-cached ads, Reels ad breaks, Profile sponsored rows, Marketplace ad fetches,
 * and Affiliate floating pills are all cleanly blocked:
 *
 * 1. NewsFeed live datastore (FeedUnitCollection X.01bC & Manager X.01c6):
 *    - X.01bC.A0I(GraphQLFeedUnitEdge, String) [feed edge swap / ad injection]
 *    - X.01bC.A0K(GraphQLFeedUnitEdge)         [addElementAtTail]
 *    - X.01bC.A01 / A0B / A0C / A0D            [live/cached feed snapshot reads]
 *    - X.01c6.A0C / Hpn                        [FeedUnitCollectionManager]
 * 2. GraphService & Pando batch transport funnels (defense-in-depth):
 *    - TreeJNI.filterNullArrayEntries(TreeJNI[])
 *    - com.facebook.pando.TreeJNI list getters
 * 3. Profile / Page sponsored rows:
 *    - X.0CO1.render(LX/02Gh;) -> returns null for sponsored GraphQLStory
 * 4. Reels ads & ad breaks:
 *    - X.06Dt.JXk (maybeInsertAds), X.06Dt.Iqh (insertSusMidcard), X.06Dt.EpT (items list)
 *    - X.06l7.A05 (Reels ad-break scheduler)
 * 5. Marketplace ads:
 *    - TigonFBNetworkingModule.sendRequest (drops RelayFBNetwork_Marketplace*Ads queries)
 * 6. Affiliate cards & floating ad pills:
 *    - X.09yA.A0B (suppresses *AdsFloatingCta* & *AffiliateFloatingCta* pills)
 *    - X.05YW.isFooterHidden$... (hides affiliate video feed footer)
 */
public final class AdFilterHooks {
    private static final String TAG = "FBClean";

    // GraphService TreeJNI field IDs (equal to Java String.hashCode())
    private static final int FIELD_CATEGORY = 50511102;            // "category"
    private static final int FIELD_NODE = 3386882;                 // "node"
    private static final int FIELD_SPONSORED_DATA = -132939024;    // "sponsored_data"
    private static final int FIELD_IS_SPONSORED = 1898781796;      // "is_sponsored"
    private static final int FIELD_IS_PROMOTED = -1730642919;      // "is_promoted"
    private static final int FIELD_AD_ID = 92655287;               // "ad_id"
    private static final int FIELD_IS_AD = 100490072;              // "is_ad"
    private static final int FIELD_TO = 3707;                      // "to"
    private static final int FIELD_TARGET_GROUP = -209020335;      // "target_group"
    private static final int FIELD_MESSAGE = 954925063;            // "message"
    private static final int FIELD_TITLE = 110371416;              // "title"
    private static final int FIELD_TEXT = 3556653;                 // "text"
    private static final int FIELD_TRACKING = 1270488759;          // "tracking"
    private static final int FIELD_SPONSORED_IMPR_URL = 1834290687;// "sponsored_impression_url"
    private static final int FIELD_BOOSTED_COMPONENT = -1247416192;// "boosted_component"

    private static final ThreadLocal<Boolean> IN_FILTER = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private final ConfigStore configStore;
    private final AtomicBoolean installedCore = new AtomicBoolean(false);
    private final AtomicInteger activeHookCount = new AtomicInteger(0);
    private final AtomicLong totalBlockedCount = new AtomicLong(0);
    private final Map<BlockReason, AtomicLong> reasonCounters = new EnumMap<>(BlockReason.class);

    // Cached reflection handles
    private volatile Class<?> gsTreeJniClass;
    private volatile Method gsGetTypeName;
    private volatile Method gsHasFieldInt;
    private volatile Method gsGetStringInt;
    private volatile Method gsGetBoolInt;
    private volatile Method gsGetTreeInt;
    private volatile Method gsIsValid;
    private volatile Method gsToDebugString;

    private volatile Class<?> baseModelWithTreeClass;
    private volatile Method baseGetCachedStringInt;
    private volatile Method baseGetCachedVirtualModelInt;

    private volatile Class<?> feedUnitEdgeClass;
    private volatile Method edgeGetCategory;
    private volatile Method edgeGetFeedUnit;  // Dvl()
    private volatile Method edgeGetNode;      // A03()

    private volatile Class<?> graphQLStoryClass;
    private volatile Method storyGetSponsoredData; // A0N()
    private volatile Method storyGetTargetGroup;   // A0h()

    private volatile Class<?> pandoTreeJniClass;
    private volatile Method pandoHasFieldStr;
    private volatile Method pandoGetBoolStr;
    private volatile Method pandoGetStrStr;

    private volatile Field feedCollectionFeedTypeField; // X.01bC.A02
    private volatile Field profileRowUnitField;         // X.0CO1.A02
    private volatile Method pillNameGetter;             // X.09yA.A0A(int)
    private volatile Method readableMapHasKey;
    private volatile Method readableMapGetString;

    private volatile Method immutableListCopyOf;

    public AdFilterHooks(ConfigStore configStore) {
        this.configStore = configStore;
        for (BlockReason r : BlockReason.values()) {
            reasonCounters.put(r, new AtomicLong(0));
        }
    }

    public int getActiveHookCount() {
        return activeHookCount.get();
    }

    public long getTotalBlockedCount() {
        return totalBlockedCount.get();
    }

    public String formatBlockedSummary() {
        long total = totalBlockedCount.get();
        if (total == 0) return "";
        StringBuilder sb = new StringBuilder();
        appendCount(sb, "Sponsored", BlockReason.SPONSORED_POST);
        appendCount(sb, "Promoted", BlockReason.PROMOTED_POST);
        appendCount(sb, "Suggested", BlockReason.SUGGESTED_POST);
        appendCount(sb, "Affiliate", BlockReason.AFFILIATE_CARD);
        appendCount(sb, "ReelsFeed", BlockReason.REELS_IN_FEED);
        appendCount(sb, "Stories", BlockReason.STORIES_IN_FEED);
        appendCount(sb, "PYMK", BlockReason.PYMK);
        appendCount(sb, "Groups", BlockReason.GROUP_POST);
        appendCount(sb, "Marketplace", BlockReason.MARKETPLACE_AD);
        appendCount(sb, "Profile", BlockReason.PROFILE_SPONSORED);
        appendCount(sb, "Search", BlockReason.SEARCH_SPONSORED);
        appendCount(sb, "ReelsAd", BlockReason.REELS_AD);
        appendCount(sb, "Keyword", BlockReason.KEYWORD_MATCH);
        return sb.toString();
    }

    private void appendCount(StringBuilder sb, String label, BlockReason reason) {
        AtomicLong c = reasonCounters.get(reason);
        long v = c != null ? c.get() : 0;
        if (v > 0) {
            if (sb.length() > 0) sb.append(" • ");
            sb.append(label).append(": ").append(v);
        }
    }

    public void recordBlocked(BlockReason reason) {
        if (reason == null || !reason.isBlocked()) return;
        totalBlockedCount.incrementAndGet();
        AtomicLong counter = reasonCounters.get(reason);
        if (counter != null) counter.incrementAndGet();
    }

    public synchronized void onTargetsResolved(ClassLoader cl, DexCacheSchema cache) {
        if (cl == null || installedCore.get()) return;

        if (!resolveReflectionHandles(cl)) {
            Log.w(TAG, "AdFilterHooks: TreeJNI not yet visible in ClassLoader; will retry on first Activity");
            return;
        }

        int hooked = 0;
        hooked += installFeedCollectionHooks(cl);
        if (installGraphServiceFunnelHook()) hooked++;
        hooked += installPandoFunnelHooks();
        hooked += installProfileAdHooks(cl);
        hooked += installReelsAdHooks(cl);
        hooked += installMarketplaceAdHooks(cl);
        hooked += installAffiliateHooks(cl);

        if (hooked > 0) {
            installedCore.set(true);
            activeHookCount.set(hooked);
            Log.i(TAG, "AdFilterHooks ACTIVE: " + hooked + " hooks installed ("
                    + configStore.getConfig().countEnabledAdToggles() + "/13 toggles enabled)");
        }
    }

    private boolean resolveReflectionHandles(ClassLoader cl) {
        try {
            gsTreeJniClass = cl.loadClass("com.facebook.graphservice.tree.TreeJNI");
            gsGetTypeName = gsTreeJniClass.getMethod("getTypeName");
            gsHasFieldInt = gsTreeJniClass.getMethod("hasFieldValue", int.class);
            gsGetStringInt = gsTreeJniClass.getMethod("getString", int.class);
            gsGetBoolInt = gsTreeJniClass.getMethod("getBooleanValue", int.class);
            gsGetTreeInt = gsTreeJniClass.getMethod("getTree", int.class);
            gsIsValid = gsTreeJniClass.getMethod("isValidGraphServicesJNIModel");
            gsToDebugString = gsTreeJniClass.getMethod("toExpensiveHumanReadableDebugString");
        } catch (Throwable t) {
            return false;
        }

        try {
            baseModelWithTreeClass = cl.loadClass("com.facebook.graphql.modelutil.BaseModelWithTree");
            baseGetCachedStringInt = baseModelWithTreeClass.getMethod("getCachedString", int.class);
            baseGetCachedVirtualModelInt = baseModelWithTreeClass.getMethod("getCachedVirtualModel", int.class);
        } catch (Throwable ignored) {
        }

        try {
            feedUnitEdgeClass = cl.loadClass("com.facebook.graphql.model.GraphQLFeedUnitEdge");
            edgeGetCategory = feedUnitEdgeClass.getMethod("Crs");
            edgeGetFeedUnit = feedUnitEdgeClass.getMethod("Dvl");
            edgeGetNode = feedUnitEdgeClass.getMethod("A03");
        } catch (Throwable ignored) {
        }

        try {
            graphQLStoryClass = cl.loadClass("com.facebook.graphql.model.GraphQLStory");
            storyGetSponsoredData = graphQLStoryClass.getMethod("A0N");
            storyGetTargetGroup = graphQLStoryClass.getMethod("A0h");
        } catch (Throwable ignored) {
        }

        try {
            pandoTreeJniClass = cl.loadClass("com.facebook.pando.TreeJNI");
            pandoHasFieldStr = pandoTreeJniClass.getMethod("hasFieldValue", String.class);
            pandoGetBoolStr = pandoTreeJniClass.getMethod("getBooleanValue", String.class);
            pandoGetStrStr = pandoTreeJniClass.getMethod("getStringValue", String.class);
        } catch (Throwable ignored) {
        }

        try {
            Class<?> immListCls = cl.loadClass("com.google.common.collect.ImmutableList");
            immutableListCopyOf = immListCls.getMethod("copyOf", Collection.class);
        } catch (Throwable ignored) {
        }

        return true;
    }

    // =========================================================================
    // 1. LIVE NEWSFEED DATASTORE HOOKS (X.01bC FeedUnitCollection & X.01c6)
    // =========================================================================

    private int installFeedCollectionHooks(ClassLoader cl) {
        if (feedUnitEdgeClass == null) return 0;
        int count = 0;

        try {
            Class<?> fucClass = cl.loadClass("X.01bC");
            try {
                feedCollectionFeedTypeField = fucClass.getDeclaredField("A02");
                feedCollectionFeedTypeField.setAccessible(true);
            } catch (Throwable ignored) {
            }

            // A. X.01bC.A0I(GraphQLFeedUnitEdge, String) -> "feed edge swap" (ad-pool single-ad injection!)
            try {
                Method mSwap = fucClass.getDeclaredMethod("A0I", feedUnitEdgeClass, String.class);
                if (NativeBridge.hook(mSwap, (thiz, params, orig) -> {
                    if (params != null && params.length >= 1 && params[0] != null
                            && !Boolean.TRUE.equals(IN_FILTER.get())) {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null) {
                            IN_FILTER.set(Boolean.TRUE);
                            try {
                                boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                                BlockReason r = classifyFeedCollectionEdge(params[0], cfg, primaryNewsFeed);
                                if (r.isBlocked()) {
                                    recordBlocked(r);
                                    logBlockedSample(r, params[0], "FUC.swap");
                                    return null;
                                }
                            } finally {
                                IN_FILTER.set(Boolean.FALSE);
                            }
                        }
                    }
                    return orig.invoke(thiz, params);
                }) != null) count++;
            } catch (Throwable t) {
                Log.w(TAG, "Hook X.01bC.A0I skipped: " + t.getMessage());
            }

            // B. X.01bC.A0K(GraphQLFeedUnitEdge) -> "FeedUnitCollection.addElementAtTail"
            try {
                Method mAddTail = fucClass.getDeclaredMethod("A0K", feedUnitEdgeClass);
                if (NativeBridge.hook(mAddTail, (thiz, params, orig) -> {
                    if (params != null && params.length >= 1 && params[0] != null
                            && !Boolean.TRUE.equals(IN_FILTER.get())) {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null) {
                            IN_FILTER.set(Boolean.TRUE);
                            try {
                                boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                                BlockReason r = classifyFeedCollectionEdge(params[0], cfg, primaryNewsFeed);
                                if (r.isBlocked()) {
                                    recordBlocked(r);
                                    logBlockedSample(r, params[0], "FUC.addTail");
                                    return Boolean.FALSE;
                                }
                            } finally {
                                IN_FILTER.set(Boolean.FALSE);
                            }
                        }
                    }
                    return orig.invoke(thiz, params);
                }) != null) count++;
            } catch (Throwable t) {
                Log.w(TAG, "Hook X.01bC.A0K skipped: " + t.getMessage());
            }

            // C. X.01bC.A01 / A0B / A0C (ImmutableList reads) & A0D(boolean) (ArrayList read)
            // Filters out disk-cached or pre-loaded ads before NewsFeed UI renders them!
            String[] immReadMethods = {"A01", "A0B", "A0C"};
            for (String mName : immReadMethods) {
                try {
                    Method m = fucClass.getDeclaredMethod(mName);
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        Object res = orig.invoke(thiz, params);
                        if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                            return res;
                        }
                        List<?> list = (List<?>) res;
                        if (list.isEmpty()) return res;
                        ModConfig cfg = configStore.getConfig();
                        if (cfg == null) return res;

                        IN_FILTER.set(Boolean.TRUE);
                        try {
                            boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                            return filterFeedEdgeList(list, cfg, primaryNewsFeed, true, "FUC." + mName);
                        } catch (Throwable ignored) {
                            return res;
                        } finally {
                            IN_FILTER.set(Boolean.FALSE);
                        }
                    }) != null) count++;
                } catch (Throwable ignored) {
                }
            }

            try {
                Method mA0D = fucClass.getDeclaredMethod("A0D", boolean.class);
                if (NativeBridge.hook(mA0D, (thiz, params, orig) -> {
                    Object res = orig.invoke(thiz, params);
                    if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                        return res;
                    }
                    List<?> list = (List<?>) res;
                    if (list.isEmpty()) return res;
                    ModConfig cfg = configStore.getConfig();
                    if (cfg == null) return res;

                    IN_FILTER.set(Boolean.TRUE);
                    try {
                        boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                        return filterFeedEdgeList(list, cfg, primaryNewsFeed, false, "FUC.A0D");
                    } catch (Throwable ignored) {
                        return res;
                    } finally {
                        IN_FILTER.set(Boolean.FALSE);
                    }
                }) != null) count++;
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Log.w(TAG, "X.01bC hooks unavailable: " + t.getMessage());
        }

        // D. X.01c6 (FeedUnitCollectionManager): A0C (static edge insert) & Hpn (snapshot read)
        try {
            Class<?> mgrClass = cl.loadClass("X.01c6");
            for (Method m : mgrClass.getDeclaredMethods()) {
                if ("A0C".equals(m.getName()) && m.getReturnType() == boolean.class) {
                    Class<?>[] pts = m.getParameterTypes();
                    int edgeIdx = -1;
                    for (int i = 0; i < pts.length; i++) {
                        if (pts[i] == feedUnitEdgeClass) {
                            edgeIdx = i;
                            break;
                        }
                    }
                    if (edgeIdx >= 0) {
                        final int fEdgeIdx = edgeIdx;
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            if (params != null && params.length > fEdgeIdx && params[fEdgeIdx] != null
                                    && !Boolean.TRUE.equals(IN_FILTER.get())) {
                                ModConfig cfg = configStore.getConfig();
                                if (cfg != null) {
                                    IN_FILTER.set(Boolean.TRUE);
                                    try {
                                        BlockReason r = classifyFeedCollectionEdge(params[fEdgeIdx], cfg, true);
                                        if (r.isBlocked()) {
                                            recordBlocked(r);
                                            logBlockedSample(r, params[fEdgeIdx], "Mgr.A0C");
                                            return Boolean.FALSE;
                                        }
                                    } finally {
                                        IN_FILTER.set(Boolean.FALSE);
                                    }
                                }
                            }
                            return orig.invoke(thiz, params);
                        }) != null) count++;
                    }
                } else if ("Hpn".equals(m.getName()) && m.getParameterTypes().length == 0) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        Object res = orig.invoke(thiz, params);
                        if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                            return res;
                        }
                        List<?> list = (List<?>) res;
                        if (list.isEmpty()) return res;
                        ModConfig cfg = configStore.getConfig();
                        if (cfg == null) return res;

                        IN_FILTER.set(Boolean.TRUE);
                        try {
                            return filterFeedEdgeList(list, cfg, true, true, "Mgr.Hpn");
                        } catch (Throwable ignored) {
                            return res;
                        } finally {
                            IN_FILTER.set(Boolean.FALSE);
                        }
                    }) != null) count++;
                }
            }
        } catch (Throwable ignored) {
        }

        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " live FeedUnitCollection (X.01bC / X.01c6) methods");
        }
        return count;
    }

    private boolean isPrimaryNewsFeedCollection(Object fucInstance) {
        if (fucInstance == null || feedCollectionFeedTypeField == null) return true;
        try {
            Object ft = feedCollectionFeedTypeField.get(fucInstance);
            if (ft == null) return true;
            String s = ft.toString().toLowerCase(Locale.ROOT);
            // Do not apply NewsFeed-only clutter toggles (group/reels/stories) inside dedicated tabs
            if (s.contains("group") || s.contains("community") || s.contains("watch")
                    || s.contains("warion") || s.contains("shorts") || s.contains("stories_tray")
                    || s.contains("profile") || s.contains("timeline")) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

    private BlockReason classifyFeedCollectionEdge(Object edge, ModConfig cfg, boolean primaryNewsFeed) {
        BlockReason reason = classifyGraphServiceItem(edge, cfg);
        if (!reason.isBlocked()) return BlockReason.NONE;
        if (!primaryNewsFeed) {
            // On non-NewsFeed tabs, only block actual ads / sponsored / promoted / keywords
            if (reason == BlockReason.SPONSORED_POST
                    || reason == BlockReason.PROMOTED_POST
                    || reason == BlockReason.KEYWORD_MATCH) {
                return reason;
            }
            return BlockReason.NONE;
        }
        return reason;
    }

    private Object filterFeedEdgeList(List<?> list, ModConfig cfg, boolean primaryNewsFeed,
                                      boolean returnImmutable, String via) throws Throwable {
        int len = list.size();
        List<Object> kept = null;
        for (int i = 0; i < len; i++) {
            Object item = list.get(i);
            if (item == null) continue;
            BlockReason reason = classifyFeedCollectionEdge(item, cfg, primaryNewsFeed);
            if (reason.isBlocked()) {
                recordBlocked(reason);
                if (kept == null) {
                    kept = new ArrayList<>(len - 1);
                    for (int j = 0; j < i; j++) {
                        Object prev = list.get(j);
                        if (prev != null) kept.add(prev);
                    }
                }
                logBlockedSample(reason, item, via);
            } else if (kept != null) {
                kept.add(item);
            }
        }
        if (kept == null) return list;
        if (returnImmutable && immutableListCopyOf != null) {
            return immutableListCopyOf.invoke(null, kept);
        }
        return new ArrayList<>(kept);
    }

    // =========================================================================
    // 2. PROFILE / PAGE SPONSORED POSTS (X.0CO1.render)
    // =========================================================================

    private int installProfileAdHooks(ClassLoader cl) {
        try {
            Class<?> profileRowCls = cl.loadClass("X.0CO1");
            profileRowUnitField = profileRowCls.getDeclaredField("A02");
            profileRowUnitField.setAccessible(true);

            for (Method m : profileRowCls.getDeclaredMethods()) {
                if ("render".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockProfileSponsored && thiz != null
                                && !Boolean.TRUE.equals(IN_FILTER.get())) {
                            IN_FILTER.set(Boolean.TRUE);
                            try {
                                Object feedUnit = profileRowUnitField.get(thiz);
                                if (feedUnit != null && isSponsoredUnit(feedUnit)) {
                                    recordBlocked(BlockReason.PROFILE_SPONSORED);
                                    logBlockedSample(BlockReason.PROFILE_SPONSORED, feedUnit, "Profile.render");
                                    return null;
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                IN_FILTER.set(Boolean.FALSE);
                            }
                        }
                        return orig.invoke(thiz, params);
                    }) != null) {
                        Log.i(TAG, "Hooked Profile sponsored renderer (X.0CO1.render)");
                        return 1;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Profile ad hook skipped: " + t.getMessage());
        }
        return 0;
    }

    // =========================================================================
    // 3. REELS ADS & AD BREAKS (X.06Dt & X.06l7)
    // =========================================================================

    private int installReelsAdHooks(ClassLoader cl) {
        int count = 0;
        try {
            Class<?> reelsCtrl = cl.loadClass("X.06Dt");
            for (Method m : reelsCtrl.getDeclaredMethods()) {
                String name = m.getName();
                // JXk = VideoHomeDataControllerImpl.maybeInsertAds
                // Iqh = VideoHomeDataControllerImpl.insertSusMidcard
                if (("JXk".equals(name) || "Iqh".equals(name))
                        && m.getReturnType() == void.class
                        && m.getParameterTypes().length == 2) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockReelsAds) {
                            recordBlocked(BlockReason.REELS_AD);
                            logBlockedSimple(BlockReason.REELS_AD, "Reels." + name);
                            return null;
                        }
                        return orig.invoke(thiz, params);
                    }) != null) count++;
                } else if ("EpT".equals(name) && m.getParameterTypes().length == 0) {
                    // EpT() returns ImmutableList of Reels items
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        Object res = orig.invoke(thiz, params);
                        ModConfig cfg = configStore.getConfig();
                        if (cfg == null || !cfg.blockReelsAds || !(res instanceof List)
                                || Boolean.TRUE.equals(IN_FILTER.get())) {
                            return res;
                        }
                        List<?> list = (List<?>) res;
                        if (list.isEmpty()) return res;
                        IN_FILTER.set(Boolean.TRUE);
                        try {
                            List<Object> kept = null;
                            for (int i = 0; i < list.size(); i++) {
                                Object item = list.get(i);
                                if (item != null && isReelsItemSponsored(item)) {
                                    recordBlocked(BlockReason.REELS_AD);
                                    if (kept == null) {
                                        kept = new ArrayList<>(list.size() - 1);
                                        for (int j = 0; j < i; j++) kept.add(list.get(j));
                                    }
                                    logBlockedSimple(BlockReason.REELS_AD, "Reels.EpT");
                                } else if (kept != null) {
                                    kept.add(item);
                                }
                            }
                            if (kept != null && immutableListCopyOf != null) {
                                return immutableListCopyOf.invoke(null, kept);
                            }
                        } catch (Throwable ignored) {
                        } finally {
                            IN_FILTER.set(Boolean.FALSE);
                        }
                        return res;
                    }) != null) count++;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "X.06Dt Reels hooks skipped: " + t.getMessage());
        }

        try {
            Class<?> adBreakSched = cl.loadClass("X.06l7");
            for (Method m : adBreakSched.getDeclaredMethods()) {
                if ("A05".equals(m.getName()) && m.getReturnType() == void.class
                        && m.getParameterTypes().length == 4) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockReelsAds) {
                            recordBlocked(BlockReason.REELS_AD);
                            logBlockedSimple(BlockReason.REELS_AD, "Reels.adBreak");
                            return null;
                        }
                        return orig.invoke(thiz, params);
                    }) != null) count++;
                }
            }
        } catch (Throwable ignored) {
        }

        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " Reels ad / ad-break methods (X.06Dt / X.06l7)");
        }
        return count;
    }

    private boolean isReelsItemSponsored(Object item) {
        if (item == null) return false;
        if (gsTreeJniClass != null && gsTreeJniClass.isInstance(item)) {
            return isSponsoredUnit(item);
        }
        // Check shallow fields for a wrapped GraphQLStory
        if (graphQLStoryClass != null) {
            try {
                Class<?> c = item.getClass();
                for (int depth = 0; depth < 3 && c != null && c != Object.class; depth++, c = c.getSuperclass()) {
                    for (Field f : c.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        if (graphQLStoryClass.isAssignableFrom(f.getType()) || f.getType() == Object.class) {
                            f.setAccessible(true);
                            Object v = f.get(item);
                            if (v != null && graphQLStoryClass.isInstance(v)) {
                                if (isSponsoredUnit(v)) return true;
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    // =========================================================================
    // 4. MARKETPLACE ADS (TigonFBNetworkingModule.sendRequest)
    // =========================================================================

    private int installMarketplaceAdHooks(ClassLoader cl) {
        try {
            Class<?> tigonNetCls = cl.loadClass("com.facebook.fbreactmodules.network.TigonFBNetworkingModule");
            Class<?> readableMapCls = cl.loadClass("com.facebook.react.bridge.ReadableMap");
            try {
                readableMapHasKey = readableMapCls.getMethod("hasKey", String.class);
                readableMapGetString = readableMapCls.getMethod("getString", String.class);
            } catch (Throwable ignored) {
            }

            for (Method m : tigonNetCls.getDeclaredMethods()) {
                if ("sendRequest".equals(m.getName()) && m.getParameterTypes().length == 9) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockMarketplaceAds && params != null && params.length >= 5) {
                            if (isMarketplaceAdRequest(params[1], params[4])) {
                                recordBlocked(BlockReason.MARKETPLACE_AD);
                                logBlockedSimple(BlockReason.MARKETPLACE_AD, "Marketplace.Tigon");
                                return null;
                            }
                        }
                        return orig.invoke(thiz, params);
                    }) != null) {
                        Log.i(TAG, "Hooked Marketplace ad request filter (TigonFBNetworkingModule.sendRequest)");
                        return 1;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Marketplace ad hook skipped: " + t.getMessage());
        }
        return 0;
    }

    private boolean isMarketplaceAdRequest(Object urlObj, Object dataMap) {
        try {
            if (dataMap != null && readableMapHasKey != null && readableMapGetString != null) {
                String tracking = "";
                if (Boolean.TRUE.equals(readableMapHasKey.invoke(dataMap, "trackingName"))) {
                    Object v = readableMapGetString.invoke(dataMap, "trackingName");
                    if (v != null) tracking = v.toString();
                }
                String body = "";
                if (Boolean.TRUE.equals(readableMapHasKey.invoke(dataMap, "string"))) {
                    Object v = readableMapGetString.invoke(dataMap, "string");
                    if (v != null) body = v.toString();
                }
                if (tracking.contains("RelayFBNetwork_Marketplace")
                        && (tracking.contains("Ads") || tracking.contains("BoostedListing")
                            || body.contains("HomeFeedAds") || body.contains("BoostedListingAds"))) {
                    return true;
                }
                if (body.contains("RelayFBNetwork_MarketplaceHomeFeedAds")
                        || body.contains("RelayFBNetwork_MarketplaceHomeFeedBoostedListingAds")) {
                    return true;
                }
            } else if (dataMap != null) {
                String dump = dataMap.toString();
                if (dump.contains("RelayFBNetwork_MarketplaceHomeFeedAds")
                        || dump.contains("RelayFBNetwork_MarketplaceHomeFeedBoostedListingAds")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // =========================================================================
    // 5. AFFILIATE CARDS & FLOATING AD PILLS (X.09yA & X.05YW)
    // =========================================================================

    private int installAffiliateHooks(ClassLoader cl) {
        int count = 0;
        try {
            Class<?> pillCls = cl.loadClass("X.09yA");
            pillNameGetter = pillCls.getDeclaredMethod("A0A", int.class);
            pillNameGetter.setAccessible(true);

            for (Method m : pillCls.getDeclaredMethods()) {
                if ("A0B".equals(m.getName()) && m.getReturnType() == boolean.class
                        && m.getParameterTypes().length == 3
                        && m.getParameterTypes()[2] == int.class) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockAffiliateCards && params != null && params.length >= 3) {
                            try {
                                String pillName = (String) pillNameGetter.invoke(null, params[2]);
                                if (pillName != null && (pillName.contains("AdsFloatingCta")
                                        || pillName.contains("AffiliateFloatingCta")
                                        || pillName.contains("OrganicAffiliate"))) {
                                    recordBlocked(BlockReason.AFFILIATE_CARD);
                                    logBlockedSimple(BlockReason.AFFILIATE_CARD, "Pill." + pillName);
                                    return Boolean.FALSE;
                                }
                            } catch (Throwable ignored) {
                            }
                        }
                        return orig.invoke(thiz, params);
                    }) != null) count++;
                }
            }
        } catch (Throwable ignored) {
        }

        try {
            Class<?> footerCls = cl.loadClass("X.05YW");
            for (Method m : footerCls.getDeclaredMethods()) {
                if (m.getName().startsWith("isFooterHidden$") && m.getReturnType() == boolean.class) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockAffiliateCards) {
                            recordBlocked(BlockReason.AFFILIATE_CARD);
                            return Boolean.TRUE;
                        }
                        return orig.invoke(thiz, params);
                    }) != null) count++;
                }
            }
        } catch (Throwable ignored) {
        }

        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " Affiliate / Floating CTA methods (X.09yA / X.05YW)");
        }
        return count;
    }

    // =========================================================================
    // 6. GRAPHSERVICE & PANDO BATCH TRANSPORT FUNNELS (DEFENSE-IN-DEPTH)
    // =========================================================================

    private boolean installGraphServiceFunnelHook() {
        try {
            Class<?> treeArrayClass = Array.newInstance(gsTreeJniClass, 0).getClass();
            Method filterNulls = gsTreeJniClass.getDeclaredMethod("filterNullArrayEntries", treeArrayClass);
            Method backup = NativeBridge.hook(filterNulls, (thiz, params, orig) -> {
                Object rawResult = orig.invoke(thiz, params);
                if (rawResult == null || Boolean.TRUE.equals(IN_FILTER.get())) {
                    return rawResult;
                }
                int len = Array.getLength(rawResult);
                if (len == 0) return rawResult;

                ModConfig cfg = configStore.getConfig();
                if (cfg == null) return rawResult;

                IN_FILTER.set(Boolean.TRUE);
                try {
                    return filterGraphServiceArray(rawResult, len, cfg);
                } catch (Throwable t) {
                    Log.w(TAG, "GraphService filter fallback: " + t.getMessage());
                    return rawResult;
                } finally {
                    IN_FILTER.set(Boolean.FALSE);
                }
            });
            if (backup != null) {
                Log.i(TAG, "Hooked TreeJNI.filterNullArrayEntries successfully");
                return true;
            }
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking TreeJNI.filterNullArrayEntries", t);
        }
        return false;
    }

    private int installPandoFunnelHooks() {
        if (pandoTreeJniClass == null || immutableListCopyOf == null) return 0;
        int count = 0;
        String[][] targets = {
            {"getTreeList", "str"},
            {"getOptionalTreeList", "str"},
            {"getTreeListByHashCode", "int"},
            {"getOptionalTreeListByHashCode", "int"},
        };
        for (String[] spec : targets) {
            try {
                Method m = spec[1].equals("str")
                        ? pandoTreeJniClass.getDeclaredMethod(spec[0], String.class, Class.class)
                        : pandoTreeJniClass.getDeclaredMethod(spec[0], int.class, Class.class);
                Method backup = NativeBridge.hook(m, (thiz, params, orig) -> {
                    Object res = orig.invoke(thiz, params);
                    if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                        return res;
                    }
                    List<?> list = (List<?>) res;
                    if (list.isEmpty()) return res;

                    ModConfig cfg = configStore.getConfig();
                    if (cfg == null) return res;

                    IN_FILTER.set(Boolean.TRUE);
                    try {
                        return filterPandoList(list, cfg);
                    } catch (Throwable t) {
                        return res;
                    } finally {
                        IN_FILTER.set(Boolean.FALSE);
                    }
                });
                if (backup != null) count++;
            } catch (Throwable ignored) {
            }
        }
        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " Pando TreeJNI list methods");
        }
        return count;
    }

    private Object filterGraphServiceArray(Object arr, int len, ModConfig cfg) throws Throwable {
        Object first = null;
        for (int i = 0; i < len; i++) {
            first = Array.get(arr, i);
            if (first != null) break;
        }
        if (first == null || !isCandidateFeedElement(first)) {
            return arr;
        }

        List<Object> kept = null;
        for (int i = 0; i < len; i++) {
            Object item = Array.get(arr, i);
            if (item == null) continue;

            BlockReason reason = classifyGraphServiceItem(item, cfg);
            if (reason.isBlocked()) {
                recordBlocked(reason);
                if (kept == null) {
                    kept = new ArrayList<>(len - 1);
                    for (int j = 0; j < i; j++) {
                        Object prev = Array.get(arr, j);
                        if (prev != null) kept.add(prev);
                    }
                }
                logBlockedSample(reason, item, "TreeJNI[]");
            } else if (kept != null) {
                kept.add(item);
            }
        }

        if (kept == null) {
            return arr;
        }

        Class<?> componentType = arr.getClass().getComponentType();
        Object filtered = Array.newInstance(componentType != null ? componentType : gsTreeJniClass, kept.size());
        for (int i = 0; i < kept.size(); i++) {
            Array.set(filtered, i, kept.get(i));
        }
        return filtered;
    }

    private Object filterPandoList(List<?> list, ModConfig cfg) throws Throwable {
        int len = list.size();
        Object first = list.get(0);
        if (first == null || !pandoTreeJniClass.isInstance(first)) return list;

        List<Object> kept = null;
        for (int i = 0; i < len; i++) {
            Object item = list.get(i);
            if (item == null) continue;
            BlockReason reason = classifyPandoItem(item, cfg);
            if (reason.isBlocked()) {
                recordBlocked(reason);
                if (kept == null) {
                    kept = new ArrayList<>(len - 1);
                    for (int j = 0; j < i; j++) kept.add(list.get(j));
                }
                logBlockedSample(reason, item, "Pando");
            } else if (kept != null) {
                kept.add(item);
            }
        }
        if (kept == null) return list;
        return immutableListCopyOf.invoke(null, kept);
    }

    // =========================================================================
    // CLASSIFICATION ENGINE
    // =========================================================================

    private boolean isCandidateFeedElement(Object item) {
        if (feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(item)) {
            return true;
        }
        String type = safeGsTypeName(item);
        if (type == null || type.isEmpty()) return false;
        return type.contains("FeedUnit")
                || type.contains("FeedEdge")
                || type.equals("Story")
                || type.contains("StoryEdge")
                || type.contains("Marketplace")
                || type.contains("BoostedListing")
                || type.contains("FbShorts")
                || type.contains("Reels")
                || type.contains("SearchResult")
                || type.contains("Serp")
                || type.contains("Timeline")
                || type.contains("PeopleYouMayKnow")
                || type.contains("StoriesTray")
                || type.contains("Sponsored")
                || type.contains("FBMultiAds");
    }

    private BlockReason classifyGraphServiceItem(Object item, ModConfig cfg) {
        String itemType = safeGsTypeName(item);
        String upperItemType = itemType != null ? itemType.toUpperCase(Locale.ROOT) : "";

        boolean isFeedEdge = (feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(item))
                || upperItemType.contains("FEEDUNITEDGE")
                || upperItemType.contains("NEWSFEEDEDGE");

        String category = "";
        Object node = null;

        if (isFeedEdge) {
            category = readEdgeCategory(item);
            node = readEdgeFeedUnit(item);
        } else if (upperItemType.endsWith("EDGE")) {
            node = safeGsGetTree(item, FIELD_NODE);
        }

        Object subject = (node != null) ? node : item;
        String nodeType = (node != null) ? safeGsTypeName(node) : itemType;
        if (nodeType == null) nodeType = "";
        String combinedType = (itemType != null && !itemType.equals(nodeType))
                ? (itemType + "|" + nodeType)
                : nodeType;

        Surface surface = inferSurface(upperItemType, nodeType);

        boolean hasSponsored = isSponsoredUnit(item) || (node != null && isSponsoredUnit(node));
        boolean hasPromoted = hasPromotedSignals(item) || (node != null && hasPromotedSignals(node));
        boolean isGroupPost = false;
        if (cfg.blockGroupPosts && surface == Surface.NEWS_FEED) {
            isGroupPost = isGroupStory(subject);
        }

        String visibleText = "";
        if (!cfg.keywordFilters.isEmpty()) {
            visibleText = extractVisibleText(subject);
        }

        UnitSignals signals = UnitSignals.builder(surface)
                .typeName(combinedType)
                .category(category)
                .sponsored(hasSponsored)
                .promoted(hasPromoted)
                .groupPost(isGroupPost)
                .topStoriesHeader(upperItemType.contains("TOPSTORIESHEADER"))
                .visibleText(visibleText)
                .build();

        BlockReason fastReason = FeedFilterEngine.evaluate(cfg, signals);
        if (fastReason.isBlocked()) {
            return fastReason;
        }

        // Deep nested-fragment inspection for NewsFeedEdge / Story / SearchResult
        if (isFeedEdge || "Story".equals(itemType) || surface == Surface.SEARCH) {
            BlockReason deepReason = inspectDeepDebugTree(item, surface, cfg);
            if (deepReason.isBlocked()) {
                return deepReason;
            }
        }

        return BlockReason.NONE;
    }

    private boolean isGroupStory(Object subject) {
        if (subject == null) return false;
        if (storyGetTargetGroup != null && graphQLStoryClass != null && graphQLStoryClass.isInstance(subject)) {
            try {
                if (storyGetTargetGroup.invoke(subject) != null) return true;
            } catch (Throwable ignored) {
            }
        }
        if (safeGsHasField(subject, FIELD_TARGET_GROUP) && safeGsGetTree(subject, FIELD_TARGET_GROUP) != null) {
            return true;
        }
        Object toObj = safeGsGetTree(subject, FIELD_TO);
        if (toObj != null && "Group".equals(safeGsTypeName(toObj))) {
            return true;
        }
        return false;
    }

    private BlockReason inspectDeepDebugTree(Object item, Surface surface, ModConfig cfg) {
        String dbg = safeGsDebugString(item);
        if (dbg == null || dbg.isEmpty()) return BlockReason.NONE;

        boolean sponsored = dbg.contains("\"SponsoredData\"")
                || dbg.contains("sponsored_data: {")
                || dbg.contains("\"sponsored_data\":{")
                || dbg.contains("\"sponsored_data\": {")
                || dbg.contains("is_sponsored: true")
                || dbg.contains("\"is_sponsored\":true")
                || dbg.contains("\"is_sponsored\": true")
                || dbg.contains("\"is_sponsored\":1")
                || dbg.contains("\"ad_id\":\"")
                || dbg.contains("\"ad_id\": \"")
                || dbg.contains("ad_id: \"")
                || dbg.contains("ad_client_token")
                || dbg.contains("sponsored_impression_url")
                || dbg.contains("\"category\":\"SPONSORED\"")
                || dbg.contains("category: SPONSORED")
                || dbg.contains("SEARCH_ADS")
                || dbg.contains("SHOPPABLE_ADS");

        boolean promoted = dbg.contains("is_promoted: true")
                || dbg.contains("\"is_promoted\":true")
                || dbg.contains("boosted_component: {")
                || dbg.contains("\"category\":\"PROMOTION\"")
                || dbg.contains("category: PROMOTION")
                || dbg.contains("PROMOTED_ENTITY_MEDIA");

        boolean suggested = dbg.contains("\"category\":\"ENGAGEMENT\"")
                || dbg.contains("category: ENGAGEMENT")
                || dbg.contains("SUGGESTED_FOR_YOU");

        boolean affiliate = dbg.contains("affiliate_disclosure")
                || dbg.contains("AffiliateStory")
                || dbg.contains("shop_now_affiliate");

        boolean pymk = dbg.contains("PeopleYouMayKnow");

        boolean groupPost = cfg.blockGroupPosts && surface == Surface.NEWS_FEED
                && (dbg.contains("\"__typename\":\"Group\"") || dbg.contains("__typename: Group"));

        String kwText = cfg.keywordFilters.isEmpty() ? "" : dbg;

        if (!sponsored && !promoted && !suggested && !affiliate && !pymk && !groupPost && kwText.isEmpty()) {
            return BlockReason.NONE;
        }

        UnitSignals deepSignals = UnitSignals.builder(surface)
                .sponsored(sponsored)
                .promoted(promoted)
                .suggested(suggested)
                .affiliate(affiliate)
                .pymk(pymk)
                .groupPost(groupPost)
                .visibleText(kwText)
                .build();

        return FeedFilterEngine.evaluate(cfg, deepSignals);
    }

    private BlockReason classifyPandoItem(Object item, ModConfig cfg) {
        boolean isSponsored = safePandoBool(item, "is_sponsored")
                || safePandoBool(item, "is_ad")
                || safePandoHasField(item, "sponsored_data")
                || safePandoHasField(item, "ad_id");
        boolean isPromoted = safePandoBool(item, "is_promoted");
        if (!isSponsored && !isPromoted && cfg.keywordFilters.isEmpty()) {
            return BlockReason.NONE;
        }
        String typeName = safePandoString(item, "__typename");
        if (typeName == null) typeName = item.getClass().getSimpleName();
        Surface surface = inferSurface(typeName.toUpperCase(Locale.ROOT), typeName);
        String text = cfg.keywordFilters.isEmpty() ? "" : safePandoString(item, "text");

        UnitSignals signals = UnitSignals.builder(surface)
                .typeName(typeName)
                .sponsored(isSponsored)
                .promoted(isPromoted)
                .visibleText(text)
                .build();
        return FeedFilterEngine.evaluate(cfg, signals);
    }

    private Surface inferSurface(String upperItemType, String nodeType) {
        String upperNode = nodeType != null ? nodeType.toUpperCase(Locale.ROOT) : "";
        if (upperItemType.contains("MARKETPLACE") || upperNode.contains("MARKETPLACE")
                || upperNode.contains("BOOSTEDLISTING")) {
            return Surface.MARKETPLACE;
        }
        if (upperItemType.contains("SEARCH") || upperItemType.contains("SERP")
                || upperNode.contains("SEARCHRESULT")) {
            return Surface.SEARCH;
        }
        if (upperItemType.contains("TIMELINE") || upperItemType.contains("PROFILE")) {
            return Surface.PROFILE;
        }
        if ((upperItemType.contains("FBSHORTS") || upperItemType.contains("SHORTFORMVIDEO")
                || upperItemType.contains("REELS"))
                && !upperItemType.contains("FEEDUNITEDGE")
                && !upperItemType.contains("NEWSFEED")) {
            return Surface.REELS_VIEWER;
        }
        return Surface.NEWS_FEED;
    }

    private Object readEdgeFeedUnit(Object edge) {
        if (feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(edge)) {
            if (edgeGetFeedUnit != null) {
                try {
                    Object u = edgeGetFeedUnit.invoke(edge);
                    if (u != null) return u;
                } catch (Throwable ignored) {
                }
            }
            if (edgeGetNode != null) {
                try {
                    Object n = edgeGetNode.invoke(edge);
                    if (n != null) return n;
                } catch (Throwable ignored) {
                }
            }
        }
        if (baseGetCachedVirtualModelInt != null && baseModelWithTreeClass != null
                && baseModelWithTreeClass.isInstance(edge)) {
            try {
                Object n = baseGetCachedVirtualModelInt.invoke(edge, FIELD_NODE);
                if (n != null) return n;
            } catch (Throwable ignored) {
            }
        }
        return safeGsGetTree(edge, FIELD_NODE);
    }

    private boolean isSponsoredUnit(Object tree) {
        if (tree == null) return false;
        if (storyGetSponsoredData != null && graphQLStoryClass != null && graphQLStoryClass.isInstance(tree)) {
            try {
                if (storyGetSponsoredData.invoke(tree) != null) return true;
            } catch (Throwable ignored) {
            }
        }
        if (safeGsHasField(tree, FIELD_SPONSORED_DATA) && safeGsGetTree(tree, FIELD_SPONSORED_DATA) != null) {
            return true;
        }
        if (safeGsBool(tree, FIELD_IS_SPONSORED) || safeGsBool(tree, FIELD_IS_AD)) {
            return true;
        }
        if (safeGsHasField(tree, FIELD_SPONSORED_IMPR_URL)) {
            String url = safeGsString(tree, FIELD_SPONSORED_IMPR_URL);
            if (url != null && !url.isEmpty()) return true;
        }
        if (safeGsHasField(tree, FIELD_AD_ID)) {
            String adId = safeGsString(tree, FIELD_AD_ID);
            if (adId != null && !adId.isEmpty()) return true;
        }
        String tracking = readTrackingJson(tree);
        if (tracking != null && !tracking.isEmpty()) {
            if (tracking.contains("\"is_sponsored\":1")
                    || tracking.contains("\"is_sponsored\":true")
                    || tracking.contains("\"ad_id\":\"")
                    || tracking.contains("\"sponsored_id\":")
                    || tracking.contains("\"ei\":\"")) {
                return true;
            }
        }
        return false;
    }

    private String readTrackingJson(Object obj) {
        if (baseGetCachedStringInt != null && baseModelWithTreeClass != null
                && baseModelWithTreeClass.isInstance(obj)) {
            try {
                String t = (String) baseGetCachedStringInt.invoke(obj, FIELD_TRACKING);
                if (t != null && !t.isEmpty()) return t;
            } catch (Throwable ignored) {
            }
        }
        return safeGsString(obj, FIELD_TRACKING);
    }

    private boolean hasPromotedSignals(Object tree) {
        if (safeGsBool(tree, FIELD_IS_PROMOTED)) return true;
        if (safeGsHasField(tree, FIELD_BOOSTED_COMPONENT) && safeGsGetTree(tree, FIELD_BOOSTED_COMPONENT) != null) {
            return true;
        }
        return false;
    }

    private String readEdgeCategory(Object edge) {
        if (edgeGetCategory != null && feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(edge)) {
            try {
                Object catEnum = edgeGetCategory.invoke(edge);
                if (catEnum != null) return catEnum.toString();
            } catch (Throwable ignored) {
            }
        }
        String s = safeGsString(edge, FIELD_CATEGORY);
        return s != null ? s : "";
    }

    private String extractVisibleText(Object subject) {
        StringBuilder sb = new StringBuilder();
        appendTreeText(sb, safeGsGetTree(subject, FIELD_MESSAGE));
        appendTreeText(sb, safeGsGetTree(subject, FIELD_TITLE));
        String direct = safeGsString(subject, FIELD_TEXT);
        if (direct != null && !direct.isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(direct);
        }
        return sb.toString();
    }

    private void appendTreeText(StringBuilder sb, Object textWithEntities) {
        if (textWithEntities == null) return;
        String t = safeGsString(textWithEntities, FIELD_TEXT);
        if (t != null && !t.isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(t);
        }
    }

    private String safeGsTypeName(Object obj) {
        if (obj == null || gsGetTypeName == null || !gsTreeJniClass.isInstance(obj)) return null;
        try {
            return (String) gsGetTypeName.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean safeGsHasField(Object obj, int fieldId) {
        if (obj == null || gsHasFieldInt == null || !gsTreeJniClass.isInstance(obj)) return false;
        try {
            if (gsIsValid != null && !Boolean.TRUE.equals(gsIsValid.invoke(obj))) return false;
            return Boolean.TRUE.equals(gsHasFieldInt.invoke(obj, fieldId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String safeGsString(Object obj, int fieldId) {
        if (!safeGsHasField(obj, fieldId)) return null;
        try {
            return (String) gsGetStringInt.invoke(obj, fieldId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean safeGsBool(Object obj, int fieldId) {
        if (!safeGsHasField(obj, fieldId)) return false;
        try {
            return Boolean.TRUE.equals(gsGetBoolInt.invoke(obj, fieldId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object safeGsGetTree(Object obj, int fieldId) {
        if (!safeGsHasField(obj, fieldId)) return null;
        try {
            return gsGetTreeInt.invoke(obj, fieldId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private String safeGsDebugString(Object obj) {
        if (obj == null || gsToDebugString == null || !gsTreeJniClass.isInstance(obj)) return null;
        try {
            if (gsIsValid != null && !Boolean.TRUE.equals(gsIsValid.invoke(obj))) return null;
            return (String) gsToDebugString.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean safePandoHasField(Object obj, String field) {
        if (obj == null || pandoHasFieldStr == null) return false;
        try {
            return Boolean.TRUE.equals(pandoHasFieldStr.invoke(obj, field));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean safePandoBool(Object obj, String field) {
        if (!safePandoHasField(obj, field) || pandoGetBoolStr == null) return false;
        try {
            return Boolean.TRUE.equals(pandoGetBoolStr.invoke(obj, field));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String safePandoString(Object obj, String field) {
        if (!safePandoHasField(obj, field) || pandoGetStrStr == null) return null;
        try {
            return (String) pandoGetStrStr.invoke(obj, field);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void logBlockedSample(BlockReason reason, Object item, String via) {
        long count = totalBlockedCount.get();
        if (count <= 30 || count % 25 == 0) {
            String type = safeGsTypeName(item);
            Log.i(TAG, "Blocked #" + count + " [" + reason.name() + "] via=" + via
                    + (type != null ? " type=" + type : ""));
        }
    }

    private void logBlockedSimple(BlockReason reason, String via) {
        long count = totalBlockedCount.get();
        if (count <= 30 || count % 25 == 0) {
            Log.i(TAG, "Blocked #" + count + " [" + reason.name() + "] via=" + via);
        }
    }
}
