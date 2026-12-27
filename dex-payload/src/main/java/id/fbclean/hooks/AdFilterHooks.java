package id.fbclean.hooks;

import android.util.Log;

import id.fbclean.NativeBridge;
import id.fbclean.config.ConfigStore;
import id.fbclean.config.ModConfig;
import id.fbclean.dex.DexCacheSchema;
import id.fbclean.dex.DexTargetResolver;
import id.fbclean.filter.FeedFilterEngine;
import id.fbclean.filter.FeedFilterEngine.BlockReason;
import id.fbclean.filter.FeedFilterEngine.Surface;
import id.fbclean.filter.FeedFilterEngine.UnitSignals;

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * High-performance, version-resilient Multi-Surface Ad & Feed Filtering Engine.
 *
 * Key properties:
 * 1. Dynamic DexKit resolution for all obfuscated Facebook X.* targets (with 590.1.0.55.111 fallback).
 * 2. 256-slot lock-free weak identity decision cache (~15ns hit, auto-invalidated on config save).
 * 3. Zero TreeJNI.toExpensiveHumanReadableDebugString() calls on UI-thread read snapshots.
 * 4. Per-group idempotent hook installation and InvocationTargetException-safe backup invocation.
 */
public final class AdFilterHooks {
    private static final String TAG = "FBClean";
    private static final long VERIFIED_FALLBACK_VERSION = 708120002L;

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

    private static final int DECISION_CACHE_SIZE = 256;
    private static final int DECISION_CACHE_MASK = DECISION_CACHE_SIZE - 1;

    private static final Field NO_STORY_FIELD;
    static {
        Field sentinel = null;
        try {
            sentinel = AdFilterHooks.class.getDeclaredField("TAG");
        } catch (NoSuchFieldException ignored) {
        }
        NO_STORY_FIELD = sentinel;
    }

    private static final ThreadLocal<Boolean> IN_FILTER = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final class DecisionEntry {
        final WeakReference<Object> ref;
        final int configGen;
        final boolean primaryFeed;
        final boolean topPosition;
        final BlockReason reason;

        DecisionEntry(Object item, int configGen, boolean primaryFeed, boolean topPosition, BlockReason reason) {
            this.ref = new WeakReference<>(item);
            this.configGen = configGen;
            this.primaryFeed = primaryFeed;
            this.topPosition = topPosition;
            this.reason = reason;
        }
    }

    private final ConfigStore configStore;
    private final long hostVersionCode;
    private final Set<String> installedGroups = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private final AtomicInteger activeHookCount = new AtomicInteger(0);
    private final AtomicLong totalBlockedCount = new AtomicLong(0);
    private final Map<BlockReason, AtomicLong> reasonCounters = new EnumMap<>(BlockReason.class);
    private final AtomicReferenceArray<DecisionEntry> decisionCache = new AtomicReferenceArray<>(DECISION_CACHE_SIZE);
    private final ConcurrentHashMap<Class<?>, Field> reelsStoryFieldCache = new ConcurrentHashMap<>();

    // Cached reflection handles
    private volatile boolean baseHandlesResolved = false;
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
    private volatile Method edgeGetFeedUnit;
    private volatile Method edgeGetNode;

    private volatile Class<?> graphQLStoryClass;
    private volatile Method storyGetSponsoredData;
    private volatile Method storyGetTargetGroup;

    private volatile Class<?> pandoTreeJniClass;
    private volatile Method pandoHasFieldStr;
    private volatile Method pandoGetBoolStr;
    private volatile Method pandoGetStrStr;

    private volatile Class<?> immutableListClass;
    private volatile Method immutableListCopyOf;
    private volatile Class<?> feedTypeClass;

    private volatile Field feedCollectionFeedTypeField;
    private volatile Field profileRowUnitField;
    private volatile Method pillNameGetter;
    private volatile Method readableMapHasKey;
    private volatile Method readableMapGetString;

    public AdFilterHooks(ConfigStore configStore, long hostVersionCode) {
        this.configStore = configStore;
        this.hostVersionCode = hostVersionCode;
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
        appendCount(sb, "TopStories", BlockReason.TOP_STORIES_HEADER);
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

    /**
     * Installs any hook groups not yet active. Safe to call multiple times as ClassLoader
     * and DexKit cache become available (per-group idempotent tracking).
     */
    public synchronized void onTargetsResolved(ClassLoader cl, DexCacheSchema cache) {
        if (cl == null) return;

        if (!baseHandlesResolved && !resolveReflectionHandles(cl)) {
            Log.w(TAG, "AdFilterHooks: TreeJNI not yet visible in ClassLoader; will retry on first Activity");
            return;
        }

        int added = 0;

        // Non-obfuscated transport & network groups (always install immediately)
        if (!installedGroups.contains("gs_funnel") && installGraphServiceFunnelHook()) {
            installedGroups.add("gs_funnel");
            added++;
        }
        if (!installedGroups.contains("pando_funnel")) {
            int n = installPandoFunnelHooks();
            if (n > 0) {
                installedGroups.add("pando_funnel");
                added += n;
            }
        }
        if (!installedGroups.contains("marketplace")) {
            int n = installMarketplaceAdHooks(cl);
            if (n > 0) {
                installedGroups.add("marketplace");
                added += n;
            }
        }

        // Dynamic DexKit-resolved groups (fallback to 708120002L only if cache not yet ready)
        boolean allowFallback = (hostVersionCode == VERIFIED_FALLBACK_VERSION);
        boolean hasUsableCache = (cache != null && cache.scannedDexCount > 1);
        if (hasUsableCache || allowFallback) {
            if (!installedGroups.contains("fuc_live")) {
                int n = installFeedCollectionHooks(cl, cache, allowFallback);
                if (n > 0) {
                    installedGroups.add("fuc_live");
                    added += n;
                }
            }
            if (!installedGroups.contains("fuc_mgr")) {
                int n = installFeedManagerHooks(cl, cache, allowFallback);
                if (n > 0) {
                    installedGroups.add("fuc_mgr");
                    added += n;
                }
            }
            if (!installedGroups.contains("profile_ads")) {
                int n = installProfileAdHooks(cl, cache, allowFallback);
                if (n > 0) {
                    installedGroups.add("profile_ads");
                    added += n;
                }
            }
            if (!installedGroups.contains("reels_ads")) {
                int n = installReelsAdHooks(cl, cache, allowFallback);
                if (n > 0) {
                    installedGroups.add("reels_ads");
                    added += n;
                }
            }
            if (!installedGroups.contains("affiliate_pills")) {
                int n = installAffiliateHooks(cl, cache, allowFallback);
                if (n > 0) {
                    installedGroups.add("affiliate_pills");
                    added += n;
                }
            }
        }

        if (added > 0) {
            int total = activeHookCount.addAndGet(added);
            Log.i(TAG, "AdFilterHooks ACTIVE: " + total + " hooks installed across "
                    + installedGroups.size() + " groups ("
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
            // Version-independent discovery of the 0-arg GraphQLFeedStoryCategory getter (Crs on 590.x)
            for (Method m : feedUnitEdgeClass.getDeclaredMethods()) {
                if (m.getParameterTypes().length == 0
                        && m.getReturnType().getName().endsWith("GraphQLFeedStoryCategory")) {
                    m.setAccessible(true);
                    edgeGetCategory = m;
                    break;
                }
            }
            if (hostVersionCode == VERIFIED_FALLBACK_VERSION) {
                try { edgeGetFeedUnit = feedUnitEdgeClass.getMethod("Dvl"); } catch (Throwable ignored) {}
                try { edgeGetNode = feedUnitEdgeClass.getMethod("A03"); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {
        }

        try {
            graphQLStoryClass = cl.loadClass("com.facebook.graphql.model.GraphQLStory");
            if (hostVersionCode == VERIFIED_FALLBACK_VERSION) {
                try { storyGetSponsoredData = graphQLStoryClass.getMethod("A0N"); } catch (Throwable ignored) {}
                try { storyGetTargetGroup = graphQLStoryClass.getMethod("A0h"); } catch (Throwable ignored) {}
            }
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
            immutableListClass = cl.loadClass("com.google.common.collect.ImmutableList");
            immutableListCopyOf = immutableListClass.getMethod("copyOf", Collection.class);
        } catch (Throwable ignored) {
        }

        try {
            feedTypeClass = cl.loadClass("com.facebook.api.feedtype.FeedType");
        } catch (Throwable ignored) {
        }

        baseHandlesResolved = true;
        return true;
    }

    // =========================================================================
    // 1. LIVE NEWSFEED DATASTORE HOOKS (FeedUnitCollection — dynamic via DexKit)
    // =========================================================================

    private int installFeedCollectionHooks(ClassLoader cl, DexCacheSchema cache, boolean allowFallback) {
        if (feedUnitEdgeClass == null) return 0;

        String fucClassName = null;
        String addTailMethodName = null;
        String source = "fallback";

        if (cache != null) {
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_FUC_ADD_TAIL)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    fucClassName = parts[0];
                    addTailMethodName = parts[1];
                    source = "DexKit";
                    break;
                }
            }
        }
        if (fucClassName == null && allowFallback) {
            fucClassName = "X.01bC";
            addTailMethodName = "A0K";
        }
        if (fucClassName == null) return 0;

        int count = 0;
        try {
            Class<?> fucClass = cl.loadClass(fucClassName);

            // Dynamically locate FeedType field by exact type
            if (feedTypeClass != null) {
                for (Field f : fucClass.getDeclaredFields()) {
                    if (!Modifier.isStatic(f.getModifiers()) && f.getType() == feedTypeClass) {
                        f.setAccessible(true);
                        feedCollectionFeedTypeField = f;
                        break;
                    }
                }
            }

            // A. Feed edge swap: unique void(GraphQLFeedUnitEdge, String) method
            for (Method m : fucClass.getDeclaredMethods()) {
                Class<?>[] pts = m.getParameterTypes();
                if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == void.class
                        && pts.length == 2 && pts[0] == feedUnitEdgeClass && pts[1] == String.class) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        if (params != null && params.length >= 1 && params[0] != null
                                && !Boolean.TRUE.equals(IN_FILTER.get())) {
                            ModConfig cfg = configStore.getConfig();
                            if (cfg != null && cfg.hasAnyActiveRule()) {
                                IN_FILTER.set(Boolean.TRUE);
                                try {
                                    boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                                    BlockReason r = classifyCachedEdge(
                                            params[0], cfg, primaryNewsFeed, false, true);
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
                        return NativeBridge.invokeBackup(orig, thiz, params);
                    }) != null) count++;
                    break;
                }
            }

            // B. addElementAtTail: boolean(GraphQLFeedUnitEdge) resolved directly by DexKit
            Method mAddTail = null;
            if (addTailMethodName != null) {
                try {
                    mAddTail = fucClass.getDeclaredMethod(addTailMethodName, feedUnitEdgeClass);
                } catch (Throwable ignored) {
                }
            }
            if (mAddTail == null) {
                for (Method m : fucClass.getDeclaredMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (!Modifier.isStatic(m.getModifiers()) && m.getReturnType() == boolean.class
                            && pts.length == 1 && pts[0] == feedUnitEdgeClass) {
                        mAddTail = m;
                        break;
                    }
                }
            }
            if (mAddTail != null) {
                if (NativeBridge.hook(mAddTail, (thiz, params, orig) -> {
                    if (params != null && params.length >= 1 && params[0] != null
                            && !Boolean.TRUE.equals(IN_FILTER.get())) {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.hasAnyActiveRule()) {
                            IN_FILTER.set(Boolean.TRUE);
                            try {
                                boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                                BlockReason r = classifyCachedEdge(
                                        params[0], cfg, primaryNewsFeed, false, true);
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
                    return NativeBridge.invokeBackup(orig, thiz, params);
                }) != null) count++;
            }

            // C. Snapshot reads: 0-arg -> ImmutableList & (boolean) -> ArrayList
            //    NEVER calls toExpensiveHumanReadableDebugString() on the UI thread (uses DecisionCache + fast checks)!
            for (Method m : fucClass.getDeclaredMethods()) {
                if (Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] pts = m.getParameterTypes();
                boolean isImmRead = (pts.length == 0 && immutableListClass != null && m.getReturnType() == immutableListClass);
                boolean isArrRead = (pts.length == 1 && pts[0] == boolean.class && m.getReturnType() == ArrayList.class);
                if (!isImmRead && !isArrRead) continue;

                final String label = "FUC." + m.getName();
                final boolean returnImmutable = isImmRead;
                if (NativeBridge.hook(m, (thiz, params, orig) -> {
                    Object res = NativeBridge.invokeBackup(orig, thiz, params);
                    if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                        return res;
                    }
                    List<?> list = (List<?>) res;
                    if (list.isEmpty()) return res;
                    ModConfig cfg = configStore.getConfig();
                    if (cfg == null || !cfg.hasAnyActiveRule()) return res;

                    IN_FILTER.set(Boolean.TRUE);
                    try {
                        boolean primaryNewsFeed = isPrimaryNewsFeedCollection(thiz);
                        return filterFeedEdgeList(list, cfg, primaryNewsFeed, returnImmutable, label);
                    } catch (Throwable ignored) {
                        return res;
                    } finally {
                        IN_FILTER.set(Boolean.FALSE);
                    }
                }) != null) count++;
            }

            if (count > 0) {
                Log.i(TAG, "Hooked " + count + " FeedUnitCollection methods on " + fucClassName + " (via " + source + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "FeedUnitCollection hooks skipped (" + fucClassName + "): " + t.getMessage());
        }
        return count;
    }

    // =========================================================================
    // 2. FEED UNIT COLLECTION MANAGER (dynamic via DexKit)
    // =========================================================================

    private int installFeedManagerHooks(ClassLoader cl, DexCacheSchema cache, boolean allowFallback) {
        if (feedUnitEdgeClass == null) return 0;

        String mgrClassName = null;
        String insertMethodName = null;
        String source = "fallback";

        if (cache != null) {
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_FUC_MGR_INSERT)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    mgrClassName = parts[0];
                    insertMethodName = parts[1];
                    source = "DexKit";
                    break;
                }
            }
            if (mgrClassName == null) {
                for (String desc : cache.getClasses(DexTargetResolver.KEY_CLS_FUC_MGR)) {
                    String cn = DexCacheSchema.descriptorToClassName(desc);
                    if (cn != null) {
                        mgrClassName = cn;
                        source = "DexKit";
                        break;
                    }
                }
            }
        }
        if (mgrClassName == null && allowFallback) {
            mgrClassName = "X.01c6";
            insertMethodName = "A0C";
        }
        if (mgrClassName == null) return 0;

        int count = 0;
        try {
            Class<?> mgrClass = cl.loadClass(mgrClassName);
            for (Method m : mgrClass.getDeclaredMethods()) {
                Class<?>[] pts = m.getParameterTypes();
                // Static/instance edge insert taking GraphQLFeedUnitEdge and returning boolean
                boolean isTargetInsert = (insertMethodName != null && insertMethodName.equals(m.getName())
                        && m.getReturnType() == boolean.class)
                        || (insertMethodName == null && Modifier.isStatic(m.getModifiers())
                        && m.getReturnType() == boolean.class && pts.length >= 4);
                if (isTargetInsert) {
                    int edgeIdx = -1;
                    for (int i = 0; i < pts.length; i++) {
                        if (pts[i] == feedUnitEdgeClass) {
                            edgeIdx = i;
                            break;
                        }
                    }
                    if (edgeIdx >= 0) {
                        final int fEdgeIdx = edgeIdx;
                        final String label = "Mgr." + m.getName();
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            if (params != null && params.length > fEdgeIdx && params[fEdgeIdx] != null
                                    && !Boolean.TRUE.equals(IN_FILTER.get())) {
                                ModConfig cfg = configStore.getConfig();
                                if (cfg != null && cfg.hasAnyActiveRule()) {
                                    IN_FILTER.set(Boolean.TRUE);
                                    try {
                                        BlockReason r = classifyCachedEdge(
                                                params[fEdgeIdx], cfg, true, false, true);
                                        if (r.isBlocked()) {
                                            recordBlocked(r);
                                            logBlockedSample(r, params[fEdgeIdx], label);
                                            return Boolean.FALSE;
                                        }
                                    } finally {
                                        IN_FILTER.set(Boolean.FALSE);
                                    }
                                }
                            }
                            return NativeBridge.invokeBackup(orig, thiz, params);
                        }) != null) count++;
                    }
                } else if (!Modifier.isStatic(m.getModifiers()) && pts.length == 0
                        && immutableListClass != null && m.getReturnType() == immutableListClass) {
                    // Snapshot read Hpn() -> ImmutableList
                    final String label = "Mgr." + m.getName();
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        Object res = NativeBridge.invokeBackup(orig, thiz, params);
                        if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                            return res;
                        }
                        List<?> list = (List<?>) res;
                        if (list.isEmpty()) return res;
                        ModConfig cfg = configStore.getConfig();
                        if (cfg == null || !cfg.hasAnyActiveRule()) return res;

                        IN_FILTER.set(Boolean.TRUE);
                        try {
                            return filterFeedEdgeList(list, cfg, true, true, label);
                        } catch (Throwable ignored) {
                            return res;
                        } finally {
                            IN_FILTER.set(Boolean.FALSE);
                        }
                    }) != null) count++;
                }
            }
            if (count > 0) {
                Log.i(TAG, "Hooked " + count + " FeedUnitCollectionManager methods on " + mgrClassName + " (via " + source + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "FeedUnitCollectionManager hooks skipped (" + mgrClassName + "): " + t.getMessage());
        }
        return count;
    }

    // =========================================================================
    // 3. PROFILE / PAGE SPONSORED POSTS (dynamic via DexKit)
    // =========================================================================

    private int installProfileAdHooks(ClassLoader cl, DexCacheSchema cache, boolean allowFallback) {
        String clsName = null;
        String renderMethodName = "render";
        String source = "fallback";

        if (cache != null) {
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_PROFILE_RENDER)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    clsName = parts[0];
                    renderMethodName = parts[1];
                    source = "DexKit";
                    break;
                }
            }
            if (clsName == null) {
                for (String desc : cache.getClasses(DexTargetResolver.KEY_CLS_PROFILE_RENDERER)) {
                    String cn = DexCacheSchema.descriptorToClassName(desc);
                    if (cn != null) {
                        clsName = cn;
                        source = "DexKit";
                        break;
                    }
                }
            }
        }
        if (clsName == null && allowFallback) {
            clsName = "X.0CO1";
        }
        if (clsName == null) return 0;

        try {
            Class<?> profileRowCls = cl.loadClass(clsName);
            if (hostVersionCode == VERIFIED_FALLBACK_VERSION && "X.0CO1".equals(clsName)) {
                try {
                    Field f = profileRowCls.getDeclaredField("A02");
                    f.setAccessible(true);
                    profileRowUnitField = f;
                } catch (Throwable ignored) {
                }
            }

            for (Method m : profileRowCls.getDeclaredMethods()) {
                if (renderMethodName.equals(m.getName()) && m.getParameterTypes().length == 1) {
                    if (NativeBridge.hook(m, (thiz, params, orig) -> {
                        ModConfig cfg = configStore.getConfig();
                        if (cfg != null && cfg.blockProfileSponsored && thiz != null
                                && !Boolean.TRUE.equals(IN_FILTER.get())) {
                            IN_FILTER.set(Boolean.TRUE);
                            try {
                                Object feedUnit = resolveProfileRowUnit(thiz);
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
                        return NativeBridge.invokeBackup(orig, thiz, params);
                    }) != null) {
                        Log.i(TAG, "Hooked Profile sponsored renderer " + clsName + "." + renderMethodName + " (via " + source + ")");
                        return 1;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Profile ad hook skipped (" + clsName + "): " + t.getMessage());
        }
        return 0;
    }

    private Object resolveProfileRowUnit(Object rowInstance) throws IllegalAccessException {
        Field f = profileRowUnitField;
        if (f != null) {
            return f.get(rowInstance);
        }
        // Version-independent discovery: find the non-static field holding a TreeJNI / GraphQLStory
        for (Field cand : rowInstance.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(cand.getModifiers()) || cand.getType().isPrimitive()) continue;
            cand.setAccessible(true);
            Object val = cand.get(rowInstance);
            if (val != null && gsTreeJniClass != null && gsTreeJniClass.isInstance(val)) {
                profileRowUnitField = cand;
                return val;
            }
        }
        return null;
    }

    // =========================================================================
    // 4. REELS ADS & AD BREAKS (dynamic via DexKit)
    // =========================================================================

    private int installReelsAdHooks(ClassLoader cl, DexCacheSchema cache, boolean allowFallback) {
        String reelsCtrlName = null;
        String maybeInsertAdsName = null;
        String insertMidcardName = null;
        String realtimeAdsName = null;
        String adBreakCoordCls = null;
        String adBreakCoordMethod = null;
        String source = "fallback";

        if (cache != null) {
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_REELS_MAYBE_INSERT_ADS)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    reelsCtrlName = parts[0];
                    maybeInsertAdsName = parts[1];
                    source = "DexKit";
                    break;
                }
            }
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_REELS_INSERT_MIDCARD)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    if (reelsCtrlName == null) reelsCtrlName = parts[0];
                    insertMidcardName = parts[1];
                    source = "DexKit";
                    break;
                }
            }
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_REELS_REALTIME_ADS)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    if (reelsCtrlName == null) reelsCtrlName = parts[0];
                    realtimeAdsName = parts[1];
                    source = "DexKit";
                    break;
                }
            }
            for (String desc : cache.getClasses(DexTargetResolver.KEY_CLS_REELS_AD_BREAK)) {
                String cn = DexCacheSchema.descriptorToClassName(desc);
                if (cn != null) {
                    adBreakCoordCls = cn;
                    source = "DexKit";
                    break;
                }
            }
        }
        if (reelsCtrlName == null && allowFallback) {
            reelsCtrlName = "X.06Dt";
            maybeInsertAdsName = "JXk";
            insertMidcardName = "Iqh";
            realtimeAdsName = "LK8";
        }
        if (adBreakCoordCls == null && allowFallback) {
            adBreakCoordCls = "X.06l7";
            adBreakCoordMethod = "A05";
        }

        int count = 0;
        if (reelsCtrlName != null) {
            try {
                Class<?> reelsCtrl = cl.loadClass(reelsCtrlName);
                for (Method m : reelsCtrl.getDeclaredMethods()) {
                    String name = m.getName();
                    boolean isVoidAdInsert = m.getReturnType() == void.class
                            && ((maybeInsertAdsName != null && maybeInsertAdsName.equals(name))
                                || (insertMidcardName != null && insertMidcardName.equals(name))
                                || (realtimeAdsName != null && realtimeAdsName.equals(name)));
                    if (isVoidAdInsert) {
                        final String label = "Reels." + name;
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            ModConfig cfg = configStore.getConfig();
                            if (cfg != null && cfg.blockReelsAds) {
                                recordBlocked(BlockReason.REELS_AD);
                                logBlockedSimple(BlockReason.REELS_AD, label);
                                return null;
                            }
                            return NativeBridge.invokeBackup(orig, thiz, params);
                        }) != null) count++;
                    } else if (!Modifier.isStatic(m.getModifiers()) && m.getParameterTypes().length == 0
                            && immutableListClass != null && m.getReturnType() == immutableListClass) {
                        // EpT() -> ImmutableList of Reels items
                        final String label = "Reels." + name;
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            Object res = NativeBridge.invokeBackup(orig, thiz, params);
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
                                        logBlockedSimple(BlockReason.REELS_AD, label);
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
                Log.w(TAG, "Reels controller hooks skipped (" + reelsCtrlName + "): " + t.getMessage());
            }
        }

        if (adBreakCoordCls != null) {
            try {
                Class<?> adBreakSched = cl.loadClass(adBreakCoordCls);
                for (Method m : adBreakSched.getDeclaredMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    boolean matchesExact = adBreakCoordMethod != null && adBreakCoordMethod.equals(m.getName())
                            && m.getReturnType() == void.class;
                    boolean matchesSignature = adBreakCoordMethod == null
                            && !Modifier.isStatic(m.getModifiers())
                            && m.getReturnType() == void.class
                            && pts.length == 4
                            && pts[1] == Integer.class && pts[2] == Integer.class && pts[3] == boolean.class;
                    if (matchesExact || matchesSignature) {
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            ModConfig cfg = configStore.getConfig();
                            if (cfg != null && cfg.blockReelsAds) {
                                recordBlocked(BlockReason.REELS_AD);
                                logBlockedSimple(BlockReason.REELS_AD, "Reels.adBreak");
                                return null;
                            }
                            return NativeBridge.invokeBackup(orig, thiz, params);
                        }) != null) count++;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " Reels ad / ad-break methods on " + reelsCtrlName
                    + " / " + adBreakCoordCls + " (via " + source + ")");
        }
        return count;
    }

    private boolean isReelsItemSponsored(Object item) {
        if (item == null) return false;
        if (gsTreeJniClass != null && gsTreeJniClass.isInstance(item)) {
            return isSponsoredUnit(item);
        }
        if (graphQLStoryClass == null) return false;

        Class<?> itemCls = item.getClass();
        Field cached = reelsStoryFieldCache.get(itemCls);
        if (cached != null) {
            if (cached == NO_STORY_FIELD) return false;
            try {
                Object v = cached.get(item);
                return v != null && graphQLStoryClass.isInstance(v) && isSponsoredUnit(v);
            } catch (Throwable ignored) {
                return false;
            }
        }

        // One-time reflection discovery per Reels item wrapper class
        Field foundField = null;
        try {
            Class<?> c = itemCls;
            outer:
            for (int depth = 0; depth < 3 && c != null && c != Object.class; depth++, c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                    if (graphQLStoryClass.isAssignableFrom(f.getType()) || f.getType() == Object.class) {
                        f.setAccessible(true);
                        Object v = f.get(item);
                        if (v != null && graphQLStoryClass.isInstance(v)) {
                            foundField = f;
                            break outer;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (foundField != null) {
            reelsStoryFieldCache.putIfAbsent(itemCls, foundField);
            try {
                Object v = foundField.get(item);
                return v != null && isSponsoredUnit(v);
            } catch (Throwable ignored) {
                return false;
            }
        }
        // Only cache negative result if the class has no Object-typed fields that might be null on this instance
        boolean hasNullableObjField = false;
        for (Field f : itemCls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())
                    && (graphQLStoryClass.isAssignableFrom(f.getType()) || f.getType() == Object.class)) {
                hasNullableObjField = true;
                break;
            }
        }
        if (!hasNullableObjField && NO_STORY_FIELD != null) {
            reelsStoryFieldCache.putIfAbsent(itemCls, NO_STORY_FIELD);
        }
        return false;
    }

    // =========================================================================
    // 5. MARKETPLACE ADS (TigonFBNetworkingModule.sendRequest)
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
                            if (isMarketplaceAdRequest(params[4])) {
                                recordBlocked(BlockReason.MARKETPLACE_AD);
                                logBlockedSimple(BlockReason.MARKETPLACE_AD, "Marketplace.Tigon");
                                return null;
                            }
                        }
                        return NativeBridge.invokeBackup(orig, thiz, params);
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

    private boolean isMarketplaceAdRequest(Object dataMap) {
        if (dataMap == null) return false;
        try {
            if (readableMapHasKey != null && readableMapGetString != null) {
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
                return body.contains("RelayFBNetwork_MarketplaceHomeFeedAds")
                        || body.contains("RelayFBNetwork_MarketplaceHomeFeedBoostedListingAds");
            }
            String dump = dataMap.toString();
            return dump.contains("RelayFBNetwork_MarketplaceHomeFeedAds")
                    || dump.contains("RelayFBNetwork_MarketplaceHomeFeedBoostedListingAds");
        } catch (Throwable ignored) {
            return false;
        }
    }

    // =========================================================================
    // 6. AFFILIATE CARDS & FLOATING AD PILLS (dynamic via DexKit)
    // =========================================================================

    private int installAffiliateHooks(ClassLoader cl, DexCacheSchema cache, boolean allowFallback) {
        String pillClsName = null;
        String pillNameMethod = null;
        String footerClsName = null;
        String source = "fallback";

        if (cache != null) {
            for (String desc : cache.getMethods(DexTargetResolver.KEY_MTH_INDICATOR_PILL_NAMES)) {
                String[] parts = DexCacheSchema.parseMethodDescriptor(desc);
                if (parts != null) {
                    pillClsName = parts[0];
                    pillNameMethod = parts[1];
                    source = "DexKit";
                    break;
                }
            }
            if (pillClsName == null) {
                for (String desc : cache.getClasses(DexTargetResolver.KEY_CLS_INDICATOR_PILL)) {
                    String cn = DexCacheSchema.descriptorToClassName(desc);
                    if (cn != null) {
                        pillClsName = cn;
                        source = "DexKit";
                        break;
                    }
                }
            }
            for (String desc : cache.getClasses(DexTargetResolver.KEY_CLS_AFFILIATE_FOOTER)) {
                String cn = DexCacheSchema.descriptorToClassName(desc);
                if (cn == null) continue;
                try {
                    Class<?> cand = cl.loadClass(cn);
                    for (Method m : cand.getDeclaredMethods()) {
                        if (m.getName().startsWith("isFooterHidden$") && m.getReturnType() == boolean.class) {
                            footerClsName = cn;
                            source = "DexKit";
                            break;
                        }
                    }
                    if (footerClsName != null) break;
                } catch (Throwable ignored) {
                }
            }
        }
        if (pillClsName == null && allowFallback) {
            pillClsName = "X.09yA";
            pillNameMethod = "A0A";
        }
        if (footerClsName == null && allowFallback) {
            footerClsName = "X.05YW";
        }

        int count = 0;
        if (pillClsName != null) {
            try {
                Class<?> pillCls = cl.loadClass(pillClsName);
                Method nameGetter = null;
                if (pillNameMethod != null) {
                    try {
                        nameGetter = pillCls.getDeclaredMethod(pillNameMethod, int.class);
                    } catch (Throwable ignored) {
                    }
                }
                if (nameGetter == null) {
                    for (Method m : pillCls.getDeclaredMethods()) {
                        Class<?>[] pts = m.getParameterTypes();
                        if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == String.class
                                && pts.length == 1 && pts[0] == int.class) {
                            nameGetter = m;
                            break;
                        }
                    }
                }
                if (nameGetter != null) {
                    nameGetter.setAccessible(true);
                    pillNameGetter = nameGetter;
                }

                // Unique static boolean(?, ?, int) eligibility gate (A0B on 590.x)
                for (Method m : pillCls.getDeclaredMethods()) {
                    Class<?>[] pts = m.getParameterTypes();
                    if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == boolean.class
                            && pts.length == 3 && pts[2] == int.class) {
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            ModConfig cfg = configStore.getConfig();
                            if (cfg != null && cfg.blockAffiliateCards && pillNameGetter != null
                                    && params != null && params.length >= 3) {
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
                            return NativeBridge.invokeBackup(orig, thiz, params);
                        }) != null) count++;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (footerClsName != null) {
            try {
                Class<?> footerCls = cl.loadClass(footerClsName);
                for (Method m : footerCls.getDeclaredMethods()) {
                    if (m.getName().startsWith("isFooterHidden$") && m.getReturnType() == boolean.class) {
                        if (NativeBridge.hook(m, (thiz, params, orig) -> {
                            ModConfig cfg = configStore.getConfig();
                            if (cfg != null && cfg.blockAffiliateCards) {
                                recordBlocked(BlockReason.AFFILIATE_CARD);
                                return Boolean.TRUE;
                            }
                            return NativeBridge.invokeBackup(orig, thiz, params);
                        }) != null) count++;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " Affiliate / Floating CTA methods on "
                    + pillClsName + " / " + footerClsName + " (via " + source + ")");
        }
        return count;
    }

    // =========================================================================
    // 7. GRAPHSERVICE & PANDO BATCH TRANSPORT FUNNELS (DEFENSE-IN-DEPTH)
    // =========================================================================

    private boolean installGraphServiceFunnelHook() {
        try {
            Class<?> treeArrayClass = Array.newInstance(gsTreeJniClass, 0).getClass();
            Method filterNulls = gsTreeJniClass.getDeclaredMethod("filterNullArrayEntries", treeArrayClass);
            Method backup = NativeBridge.hook(filterNulls, (thiz, params, orig) -> {
                Object rawResult = NativeBridge.invokeBackup(orig, thiz, params);
                if (rawResult == null || Boolean.TRUE.equals(IN_FILTER.get())) {
                    return rawResult;
                }
                int len = Array.getLength(rawResult);
                if (len == 0) return rawResult;

                ModConfig cfg = configStore.getConfig();
                if (cfg == null || !cfg.hasAnyActiveRule()) return rawResult;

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
                    Object res = NativeBridge.invokeBackup(orig, thiz, params);
                    if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                        return res;
                    }
                    List<?> list = (List<?>) res;
                    if (list.isEmpty()) return res;

                    ModConfig cfg = configStore.getConfig();
                    if (cfg == null || !cfg.hasAnyActiveRule()) return res;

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

            boolean isTopPos = (i <= 1);
            BlockReason reason = classifyCachedEdge(item, cfg, true, isTopPos, true);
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

    private Object filterFeedEdgeList(List<?> list, ModConfig cfg, boolean primaryNewsFeed,
                                      boolean returnImmutable, String via) throws Throwable {
        int len = list.size();
        List<Object> kept = null;
        for (int i = 0; i < len; i++) {
            Object item = list.get(i);
            if (item == null) continue;
            // Read-snapshot path: allowDeepInspect = false -> ZERO toExpensiveHumanReadableDebugString() on UI thread!
            boolean isTopPos = (i <= 1);
            BlockReason reason = classifyCachedEdge(item, cfg, primaryNewsFeed, isTopPos, false);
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
    // CACHED CLASSIFICATION ENGINE (O(1) 256-slot Weak Identity Cache)
    // =========================================================================

    private BlockReason classifyCachedEdge(Object item, ModConfig cfg, boolean primaryNewsFeed,
                                           boolean topPosition, boolean allowDeepInspect) {
        int cfgGen = configStore.getGeneration();
        int slot = System.identityHashCode(item) & DECISION_CACHE_MASK;
        DecisionEntry ce = decisionCache.get(slot);
        if (ce != null && ce.configGen == cfgGen
                && ce.primaryFeed == primaryNewsFeed
                && ce.topPosition == topPosition
                && ce.ref.get() == item) {
            return ce.reason;
        }

        BlockReason reason = classifyGraphServiceItem(item, cfg, topPosition, allowDeepInspect);
        if (reason.isBlocked() && !primaryNewsFeed) {
            // On non-NewsFeed tabs (Groups, Watch, Profile), only block ads/promoted/keywords
            if (reason != BlockReason.SPONSORED_POST
                    && reason != BlockReason.PROMOTED_POST
                    && reason != BlockReason.KEYWORD_MATCH) {
                reason = BlockReason.NONE;
            }
        }

        decisionCache.set(slot, new DecisionEntry(item, cfgGen, primaryNewsFeed, topPosition, reason));
        return reason;
    }

    private boolean isPrimaryNewsFeedCollection(Object fucInstance) {
        if (fucInstance == null || feedCollectionFeedTypeField == null) return true;
        try {
            Object ft = feedCollectionFeedTypeField.get(fucInstance);
            if (ft == null) return true;
            String s = ft.toString();
            if (FeedFilterEngine.containsIgnoreCase(s, "group")
                    || FeedFilterEngine.containsIgnoreCase(s, "community")
                    || FeedFilterEngine.containsIgnoreCase(s, "watch")
                    || FeedFilterEngine.containsIgnoreCase(s, "warion")
                    || FeedFilterEngine.containsIgnoreCase(s, "shorts")
                    || FeedFilterEngine.containsIgnoreCase(s, "stories_tray")
                    || FeedFilterEngine.containsIgnoreCase(s, "profile")
                    || FeedFilterEngine.containsIgnoreCase(s, "timeline")) {
                return false;
            }
        } catch (Throwable ignored) {
        }
        return true;
    }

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

    private BlockReason classifyGraphServiceItem(Object item, ModConfig cfg,
                                                 boolean topPosition, boolean allowDeepInspect) {
        String itemType = safeGsTypeName(item);

        boolean isFeedEdge = (feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(item))
                || FeedFilterEngine.containsIgnoreCase(itemType, "FEEDUNITEDGE")
                || FeedFilterEngine.containsIgnoreCase(itemType, "NEWSFEEDEDGE");

        String category = "";
        Object node = null;

        if (isFeedEdge) {
            category = readEdgeCategory(item);
            node = readEdgeFeedUnit(item);
        } else if (itemType != null && (itemType.endsWith("Edge") || itemType.endsWith("EDGE"))) {
            node = safeGsGetTree(item, FIELD_NODE);
        }

        Object subject = (node != null) ? node : item;
        String nodeType = (node != null) ? safeGsTypeName(node) : itemType;
        if (nodeType == null) nodeType = "";
        String combinedType = (itemType != null && !itemType.equals(nodeType))
                ? (itemType + "|" + nodeType)
                : nodeType;

        Surface surface = inferSurface(itemType, nodeType);

        boolean hasSponsored = isSponsoredUnit(item) || (node != null && isSponsoredUnit(node));
        boolean hasPromoted = hasPromotedSignals(item) || (node != null && hasPromotedSignals(node));
        boolean isGroupPost = (cfg.blockGroupPosts && surface == Surface.NEWS_FEED) && isGroupStory(subject);

        boolean isTopStoriesHeader = FeedFilterEngine.containsIgnoreCase(itemType, "TOPSTORIESHEADER")
                || (topPosition && surface == Surface.NEWS_FEED
                    && (FeedFilterEngine.containsIgnoreCase(combinedType, "STORIESTRAYFEEDUNIT")
                        || FeedFilterEngine.containsIgnoreCase(category, "MULTI_FB_STORIES_TRAY")));

        String visibleText = cfg.getLowerKeywordFilters().length > 0 ? extractVisibleText(subject) : "";

        UnitSignals signals = UnitSignals.builder(surface)
                .typeName(combinedType)
                .category(category)
                .sponsored(hasSponsored)
                .promoted(hasPromoted)
                .groupPost(isGroupPost)
                .topStoriesHeader(isTopStoriesHeader)
                .visibleText(visibleText)
                .build();

        BlockReason fastReason = FeedFilterEngine.evaluate(cfg, signals);
        if (fastReason.isBlocked()) {
            return fastReason;
        }

        // Deep nested-fragment inspection ONLY at ingestion boundaries (never on UI read snapshots!)
        if (allowDeepInspect && (isFeedEdge || "Story".equals(itemType) || surface == Surface.SEARCH)) {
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
        return toObj != null && "Group".equals(safeGsTypeName(toObj));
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

        String kwText = cfg.getLowerKeywordFilters().length == 0 ? "" : dbg;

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
        if (!isSponsored && !isPromoted && cfg.getLowerKeywordFilters().length == 0) {
            return BlockReason.NONE;
        }
        String typeName = safePandoString(item, "__typename");
        if (typeName == null) typeName = item.getClass().getSimpleName();
        Surface surface = inferSurface(typeName, typeName);
        String text = cfg.getLowerKeywordFilters().length == 0 ? "" : safePandoString(item, "text");

        UnitSignals signals = UnitSignals.builder(surface)
                .typeName(typeName)
                .sponsored(isSponsored)
                .promoted(isPromoted)
                .visibleText(text)
                .build();
        return FeedFilterEngine.evaluate(cfg, signals);
    }

    private Surface inferSurface(String itemType, String nodeType) {
        if (FeedFilterEngine.containsIgnoreCase(itemType, "MARKETPLACE")
                || FeedFilterEngine.containsIgnoreCase(nodeType, "MARKETPLACE")
                || FeedFilterEngine.containsIgnoreCase(nodeType, "BOOSTEDLISTING")) {
            return Surface.MARKETPLACE;
        }
        if (FeedFilterEngine.containsIgnoreCase(itemType, "SEARCH")
                || FeedFilterEngine.containsIgnoreCase(itemType, "SERP")
                || FeedFilterEngine.containsIgnoreCase(nodeType, "SEARCHRESULT")) {
            return Surface.SEARCH;
        }
        if (FeedFilterEngine.containsIgnoreCase(itemType, "TIMELINE")
                || FeedFilterEngine.containsIgnoreCase(itemType, "PROFILE")) {
            return Surface.PROFILE;
        }
        if ((FeedFilterEngine.containsIgnoreCase(itemType, "FBSHORTS")
                || FeedFilterEngine.containsIgnoreCase(itemType, "SHORTFORMVIDEO")
                || FeedFilterEngine.containsIgnoreCase(itemType, "REELS"))
                && !FeedFilterEngine.containsIgnoreCase(itemType, "FEEDUNITEDGE")
                && !FeedFilterEngine.containsIgnoreCase(itemType, "NEWSFEED")) {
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
        return safeGsHasField(tree, FIELD_BOOSTED_COMPONENT) && safeGsGetTree(tree, FIELD_BOOSTED_COMPONENT) != null;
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
        if (count <= 10) {
            String type = safeGsTypeName(item);
            Log.i(TAG, "Blocked #" + count + " [" + reason.name() + "] via=" + via
                    + (type != null ? " type=" + type : ""));
        } else if (count % 250 == 0) {
            Log.i(TAG, "Blocked #" + count + " summary: " + formatBlockedSummary());
        } else if (Log.isLoggable(TAG, Log.VERBOSE)) {
            String type = safeGsTypeName(item);
            Log.d(TAG, "Blocked #" + count + " [" + reason.name() + "] via=" + via
                    + (type != null ? " type=" + type : ""));
        }
    }

    private void logBlockedSimple(BlockReason reason, String via) {
        long count = totalBlockedCount.get();
        if (count <= 10) {
            Log.i(TAG, "Blocked #" + count + " [" + reason.name() + "] via=" + via);
        } else if (count % 250 == 0) {
            Log.i(TAG, "Blocked #" + count + " summary: " + formatBlockedSummary());
        } else if (Log.isLoggable(TAG, Log.VERBOSE)) {
            Log.d(TAG, "Blocked #" + count + " [" + reason.name() + "] via=" + via);
        }
    }
}
