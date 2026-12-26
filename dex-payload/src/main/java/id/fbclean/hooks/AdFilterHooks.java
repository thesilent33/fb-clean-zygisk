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
import java.lang.reflect.Method;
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
 * Phase 2 Ad & Feed Filtering Engine.
 *
 * Covers both batch and single-edge/CSR delivery paths:
 * 1. GraphService batch funnel: TreeJNI.filterNullArrayEntries(TreeJNI[])
 * 2. Pando batch funnel: com.facebook.pando.TreeJNI list getters
 * 3. NewsFeed CSR / streaming collection funnel (resolved via DexKit feed_unit_edge):
 *    - addNewEdgeToCollection(..., GraphQLFeedUnitEdge, ...) -> skip inserting blocked edges
 *    - Hpn() / FeedUnitEdgeStore ImmutableList getters -> scrub cached CSR edges before UI render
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
    private final AtomicBoolean installedCsr = new AtomicBoolean(false);
    private final AtomicInteger activeHookCount = new AtomicInteger(0);
    private final AtomicLong totalBlockedCount = new AtomicLong(0);
    private final AtomicInteger allowedSampleLogs = new AtomicInteger(0);
    private final Map<BlockReason, AtomicLong> reasonCounters = new EnumMap<>(BlockReason.class);

    // Cached reflection handles
    private volatile Class<?> gsTreeJniClass;
    private volatile Method gsGetTypeName;
    private volatile Method gsHasFieldInt;
    private volatile Method gsGetStringInt;
    private volatile Method gsGetBoolInt;
    private volatile Method gsGetTreeInt;

    private volatile Class<?> baseModelWithTreeClass;
    private volatile Method baseGetCachedStringInt;
    private volatile Method baseGetCachedVirtualModelInt;

    private volatile Class<?> feedUnitEdgeClass;
    private volatile Method edgeGetCategory;
    private volatile Method edgeGetNode;
    private volatile Method edgeGetTracking;

    private volatile Class<?> graphQLStoryClass;
    private volatile Method storyGetSponsoredData;

    private volatile Class<?> pandoTreeJniClass;
    private volatile Method pandoHasFieldStr;
    private volatile Method pandoGetBoolStr;
    private volatile Method pandoGetStrStr;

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
        if (cl == null) return;

        if (!installedCore.get()) {
            if (!resolveReflectionHandles(cl)) {
                Log.w(TAG, "AdFilterHooks: TreeJNI not yet visible in ClassLoader; will retry on first Activity");
                return;
            }
            int hooked = 0;
            if (installGraphServiceFunnelHook()) hooked++;
            hooked += installPandoFunnelHooks();
            if (hooked > 0) {
                installedCore.set(true);
                activeHookCount.addAndGet(hooked);
            }
        }

        if (installedCore.get() && !installedCsr.get() && cache != null) {
            int csrHooked = installCsrCollectionHooks(cl, cache);
            if (csrHooked > 0) {
                installedCsr.set(true);
                activeHookCount.addAndGet(csrHooked);
            }
        }

        Log.i(TAG, "AdFilterHooks ACTIVE: " + activeHookCount.get() + " hooks ("
                + configStore.getConfig().countEnabledAdToggles() + "/13 toggles enabled)");
    }

    private boolean resolveReflectionHandles(ClassLoader cl) {
        try {
            gsTreeJniClass = cl.loadClass("com.facebook.graphservice.tree.TreeJNI");
            gsGetTypeName = gsTreeJniClass.getMethod("getTypeName");
            gsHasFieldInt = gsTreeJniClass.getMethod("hasFieldValue", int.class);
            gsGetStringInt = gsTreeJniClass.getMethod("getString", int.class);
            gsGetBoolInt = gsTreeJniClass.getMethod("getBooleanValue", int.class);
            gsGetTreeInt = gsTreeJniClass.getMethod("getTree", int.class);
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
            edgeGetNode = feedUnitEdgeClass.getMethod("A03");
            edgeGetTracking = feedUnitEdgeClass.getMethod("CwO");
        } catch (Throwable ignored) {
        }

        try {
            graphQLStoryClass = cl.loadClass("com.facebook.graphql.model.GraphQLStory");
            // On 590.1.0.55.111, A0N() returns sponsored_data (field hash -132939024)
            storyGetSponsoredData = graphQLStoryClass.getMethod("A0N");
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

    /**
     * Hooks single-edge CSR insertion (`addNewEdgeToCollection`) and live/store `ImmutableList`
     * getters discovered via DexKit's `feed_unit_edge` candidates.
     */
    private int installCsrCollectionHooks(ClassLoader cl, DexCacheSchema cache) {
        if (feedUnitEdgeClass == null || immutableListCopyOf == null) return 0;
        List<String> candidates = cache.classes.get("feed_unit_edge");
        if (candidates == null || candidates.isEmpty()) return 0;

        int hooked = 0;
        for (String desc : candidates) {
            String className = descriptorToClassName(desc);
            if (className == null) continue;
            try {
                Class<?> cls = cl.loadClass(className);
                for (Method m : cls.getDeclaredMethods()) {
                    String name = m.getName();
                    Class<?> ret = m.getReturnType();
                    Class<?>[] params = m.getParameterTypes();

                    // 1. Live NewsFeed single-edge insertion: addNewEdgeToCollection(Builder, GraphQLFeedUnitEdge, ...) -> boolean
                    if ("addNewEdgeToCollection".equals(name)
                            && ret == boolean.class
                            && params.length >= 2
                            && params[1] == feedUnitEdgeClass) {
                        Method bk = NativeBridge.hook(m, (thiz, args, orig) -> {
                            if (args != null && args.length >= 2 && args[1] != null
                                    && !Boolean.TRUE.equals(IN_FILTER.get())) {
                                ModConfig cfg = configStore.getConfig();
                                if (cfg != null) {
                                    IN_FILTER.set(Boolean.TRUE);
                                    try {
                                        BlockReason r = classifyGraphServiceItem(args[1], cfg);
                                        if (r.isBlocked()) {
                                            recordBlocked(r);
                                            logBlockedSample(r, args[1], "CSR-insert");
                                            return Boolean.FALSE;
                                        }
                                        logAllowedSample(args[1], "CSR-insert");
                                    } finally {
                                        IN_FILTER.set(Boolean.FALSE);
                                    }
                                }
                            }
                            return orig.invoke(thiz, args);
                        });
                        if (bk != null) {
                            hooked++;
                            Log.i(TAG, "Hooked CSR insert: " + className + "." + name);
                        }
                    }

                    // 2. Live NewsFeed collection snapshot getter (0-arg -> ImmutableList) & FeedUnitEdgeStore loader
                    boolean isSnapshotGetter = "Hpn".equals(name) && params.length == 0
                            && "com.google.common.collect.ImmutableList".equals(ret.getName());
                    boolean isEdgeStoreLoader = ("A0A".equals(name) || "A04".equals(name))
                            && "com.google.common.collect.ImmutableList".equals(ret.getName())
                            && params.length >= 2;
                    if (isSnapshotGetter || isEdgeStoreLoader) {
                        Method bk = NativeBridge.hook(m, (thiz, args, orig) -> {
                            Object res = orig.invoke(thiz, args);
                            if (!(res instanceof List) || Boolean.TRUE.equals(IN_FILTER.get())) {
                                return res;
                            }
                            List<?> list = (List<?>) res;
                            if (list.isEmpty()) return res;
                            ModConfig cfg = configStore.getConfig();
                            if (cfg == null) return res;

                            IN_FILTER.set(Boolean.TRUE);
                            try {
                                return filterFeedEdgeImmutableList(list, cfg, className + "." + name);
                            } catch (Throwable t) {
                                return res;
                            } finally {
                                IN_FILTER.set(Boolean.FALSE);
                            }
                        });
                        if (bk != null) {
                            hooked++;
                            Log.i(TAG, "Hooked CSR list getter: " + className + "." + name);
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "CSR candidate inspect failed for " + className + ": " + t.getMessage());
            }
        }
        return hooked;
    }

    private Object filterFeedEdgeImmutableList(List<?> list, ModConfig cfg, String tag) throws Throwable {
        Object first = list.get(0);
        if (first == null || !gsTreeJniClass.isInstance(first)) return list;

        int len = list.size();
        List<Object> kept = null;
        for (int i = 0; i < len; i++) {
            Object item = list.get(i);
            if (item == null) continue;
            BlockReason r = classifyGraphServiceItem(item, cfg);
            if (r.isBlocked()) {
                recordBlocked(r);
                if (kept == null) {
                    kept = new ArrayList<>(len - 1);
                    for (int j = 0; j < i; j++) kept.add(list.get(j));
                }
                logBlockedSample(r, item, tag);
            } else {
                if (kept != null) kept.add(item);
                logAllowedSample(item, tag);
            }
        }
        if (kept == null) return list;
        return immutableListCopyOf.invoke(null, kept);
    }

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
            } else {
                if (kept != null) kept.add(item);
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
            } else if (kept != null) {
                kept.add(item);
            }
        }
        if (kept == null) return list;
        return immutableListCopyOf.invoke(null, kept);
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
                || type.contains("Sponsored");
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
            node = readEdgeNode(item);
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

        boolean hasSponsored = hasSponsoredSignals(item) || (node != null && hasSponsoredSignals(node));
        boolean hasPromoted = hasPromotedSignals(item) || (node != null && hasPromotedSignals(node));
        boolean isGroupPost = false;
        if (cfg.blockGroupPosts && surface == Surface.NEWS_FEED && "Story".equals(nodeType)) {
            Object toObj = safeGsGetTree(subject, FIELD_TO);
            if (toObj != null && "Group".equals(safeGsTypeName(toObj))) {
                isGroupPost = true;
            }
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

        return FeedFilterEngine.evaluate(cfg, signals);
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

    private Object readEdgeNode(Object edge) {
        if (edgeGetNode != null && feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(edge)) {
            try {
                Object n = edgeGetNode.invoke(edge);
                if (n != null) return n;
            } catch (Throwable ignored) {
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

    private boolean hasSponsoredSignals(Object tree) {
        // 1. Direct GraphQLStory.A0N() -> sponsored_data (reads BaseModelWithTree cache + TreeJNI)
        if (storyGetSponsoredData != null && graphQLStoryClass != null && graphQLStoryClass.isInstance(tree)) {
            try {
                if (storyGetSponsoredData.invoke(tree) != null) return true;
            } catch (Throwable ignored) {
            }
        }
        // 2. Generic TreeJNI sponsored_data / is_sponsored / is_ad / ad_id / sponsored_impression_url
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
        // 3. Inspect tracking JSON (catches CSR-reconstructed ads where sponsored_data wasn't materialized)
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
        if (edgeGetTracking != null && feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(obj)) {
            try {
                String t = (String) edgeGetTracking.invoke(obj);
                if (t != null && !t.isEmpty()) return t;
            } catch (Throwable ignored) {
            }
        }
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
        return safeGsBool(tree, FIELD_IS_PROMOTED)
                || (safeGsHasField(tree, FIELD_BOOSTED_COMPONENT)
                && safeGsGetTree(tree, FIELD_BOOSTED_COMPONENT) != null);
    }

    private String readEdgeCategory(Object edge) {
        if (edgeGetCategory != null && feedUnitEdgeClass != null && feedUnitEdgeClass.isInstance(edge)) {
            try {
                Object catEnum = edgeGetCategory.invoke(edge);
                if (catEnum != null) return catEnum.toString();
            } catch (Throwable ignored) {
            }
        }
        String raw = safeGsString(edge, FIELD_CATEGORY);
        return raw != null ? raw : "";
    }

    private String extractVisibleText(Object subject) {
        StringBuilder sb = new StringBuilder();
        Object msg = safeGsGetTree(subject, FIELD_MESSAGE);
        if (msg != null) {
            String t = safeGsString(msg, FIELD_TEXT);
            if (t != null && !t.isEmpty()) sb.append(t).append(' ');
        }
        Object title = safeGsGetTree(subject, FIELD_TITLE);
        if (title != null) {
            String t = safeGsString(title, FIELD_TEXT);
            if (t != null && !t.isEmpty()) sb.append(t);
        }
        return sb.toString();
    }

    private void logBlockedSample(BlockReason reason, Object item, String src) {
        long count = totalBlockedCount.get();
        if (count <= 25 || (count % 20 == 0)) {
            Log.i(TAG, "Blocked #" + count + " [" + reason + "] via=" + src + " type=" + safeGsTypeName(item));
        }
    }

    private void logAllowedSample(Object item, String src) {
        if (allowedSampleLogs.get() >= 15) return;
        int idx = allowedSampleLogs.incrementAndGet();
        if (idx > 15) return;
        String cat = readEdgeCategory(item);
        Object node = readEdgeNode(item);
        String nt = node != null ? safeGsTypeName(node) : safeGsTypeName(item);
        Log.d(TAG, "Allowed #" + idx + " via=" + src + " cat=" + cat + " nodeType=" + nt);
    }

    public static String descriptorToClassName(String descriptor) {
        if (descriptor == null || descriptor.length() < 3) return null;
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        }
        return descriptor.replace('/', '.');
    }

    private String safeGsTypeName(Object obj) {
        try {
            return (String) gsGetTypeName.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean safeGsHasField(Object obj, int hash) {
        try {
            return Boolean.TRUE.equals(gsHasFieldInt.invoke(obj, hash));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String safeGsString(Object obj, int hash) {
        try {
            return (String) gsGetStringInt.invoke(obj, hash);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean safeGsBool(Object obj, int hash) {
        try {
            return Boolean.TRUE.equals(gsGetBoolInt.invoke(obj, hash));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object safeGsGetTree(Object obj, int hash) {
        try {
            return gsGetTreeInt.invoke(obj, hash);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean safePandoHasField(Object obj, String field) {
        try {
            return Boolean.TRUE.equals(pandoHasFieldStr.invoke(obj, field));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean safePandoBool(Object obj, String field) {
        try {
            return Boolean.TRUE.equals(pandoGetBoolStr.invoke(obj, field));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private String safePandoString(Object obj, String field) {
        try {
            return (String) pandoGetStrStr.invoke(obj, field);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
