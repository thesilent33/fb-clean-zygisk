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
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Phase 2 Ad & Feed Filtering Engine.
 *
 * Covers batch, Pando, and GraphQL @stream / single-edge delivery paths:
 * 1. GraphService batch funnel: TreeJNI.filterNullArrayEntries(TreeJNI[])
 * 2. Pando batch funnel: com.facebook.pando.TreeJNI list getters
 * 3. GraphQLServiceJNI stream & connection edge insertion:
 *    - handleQuery(..., DataCallbacks, ...) -> drop single-edge streamed ad chunks
 *    - appendEdgeForKey / prependEdgeForKey / pandoAppendEdgeForKey / pandoPrependEdgeForKey
 * 4. Deep NewsFeedEdge inspection (fast field hashes + nested-fragment debug-string fallback
 *    for obfuscated/nested SponsoredData / ad_id / is_sponsored / keyword matching).
 */
public final class AdFilterHooks {
    private static final String TAG = "FBClean";

    // GraphService TreeJNI field IDs (equal to Java String.hashCode())
    private static final int FIELD_CATEGORY = 50511102;            // "category"
    private static final int FIELD_NODE = 3386882;                 // "node"
    private static final int FIELD_EDGE = 3108285;                 // "edge"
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
    private volatile Method gsIsValid;
    private volatile Method gsToDebugString;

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

    private volatile Class<?> graphQLServiceJniClass;
    private volatile Class<?> graphQLQueryClass;
    private volatile Class<?> dataCallbacksInterface;
    private volatile Class<?> treeInterface;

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
        if (installGraphServiceFunnelHook()) hooked++;
        hooked += installPandoFunnelHooks();
        hooked += installGraphQLServiceStreamHooks(cl);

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
            edgeGetNode = feedUnitEdgeClass.getMethod("A03");
            edgeGetTracking = feedUnitEdgeClass.getMethod("CwO");
        } catch (Throwable ignored) {
        }

        try {
            graphQLStoryClass = cl.loadClass("com.facebook.graphql.model.GraphQLStory");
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
            graphQLServiceJniClass = cl.loadClass("com.facebook.graphservice.fb.GraphQLServiceJNI");
            graphQLQueryClass = cl.loadClass("com.facebook.graphservice.interfaces.GraphQLQuery");
            dataCallbacksInterface = cl.loadClass("com.facebook.graphservice.interfaces.GraphQLService$DataCallbacks");
            treeInterface = cl.loadClass("com.facebook.graphservice.interfaces.Tree");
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
     * Hooks GraphQLServiceJNI single-edge connection updates and @stream DataCallbacks.
     */
    private int installGraphQLServiceStreamHooks(ClassLoader cl) {
        if (graphQLServiceJniClass == null) return 0;
        int count = 0;

        // 1. Connection single-edge mutators: appendEdgeForKey / prependEdgeForKey (+ Pando variants)
        if (treeInterface != null) {
            String[] edgeMethods = {
                "appendEdgeForKey",
                "prependEdgeForKey",
                "pandoAppendEdgeForKey",
                "pandoPrependEdgeForKey"
            };
            for (String mName : edgeMethods) {
                try {
                    Method m = graphQLServiceJniClass.getDeclaredMethod(mName, String.class, treeInterface);
                    Method bk = NativeBridge.hook(m, (thiz, params, orig) -> {
                        if (params != null && params.length >= 2 && params[1] != null
                                && gsTreeJniClass.isInstance(params[1])
                                && !Boolean.TRUE.equals(IN_FILTER.get())) {
                            ModConfig cfg = configStore.getConfig();
                            if (cfg != null) {
                                IN_FILTER.set(Boolean.TRUE);
                                try {
                                    BlockReason r = classifyGraphServiceItem(params[1], cfg);
                                    if (r.isBlocked()) {
                                        recordBlocked(r);
                                        logBlockedSample(r, params[1], mName);
                                        return null;
                                    }
                                } finally {
                                    IN_FILTER.set(Boolean.FALSE);
                                }
                            }
                        }
                        return orig.invoke(thiz, params);
                    });
                    if (bk != null) count++;
                } catch (Throwable ignored) {
                }
            }
        }

        // 2. Wrap GraphQLService$DataCallbacks in handleQuery to drop single-edge @stream ad chunks
        if (graphQLQueryClass != null && dataCallbacksInterface != null) {
            Method[] queryMethods = null;
            try {
                Method h3 = graphQLServiceJniClass.getDeclaredMethod(
                        "handleQuery", graphQLQueryClass, dataCallbacksInterface, Executor.class);
                Method h4 = graphQLServiceJniClass.getDeclaredMethod(
                        "handleQuery", graphQLQueryClass, dataCallbacksInterface, Executor.class, String.class);
                queryMethods = new Method[]{h3, h4};
            } catch (Throwable ignored) {
            }
            if (queryMethods != null) {
                for (Method m : queryMethods) {
                    Method bk = NativeBridge.hook(m, (thiz, params, orig) -> {
                        if (params != null && params.length >= 2 && params[1] != null
                                && !Proxy.isProxyClass(params[1].getClass())) {
                            final Object realCb = params[1];
                            try {
                                Object wrapped = Proxy.newProxyInstance(
                                        cl,
                                        new Class<?>[]{dataCallbacksInterface},
                                        (proxy, cbMethod, cbArgs) -> {
                                            if ("onUpdate".equals(cbMethod.getName())
                                                    && cbArgs != null && cbArgs.length >= 1
                                                    && cbArgs[0] != null
                                                    && gsTreeJniClass.isInstance(cbArgs[0])
                                                    && !Boolean.TRUE.equals(IN_FILTER.get())) {
                                                ModConfig cfg = configStore.getConfig();
                                                if (cfg != null && shouldDropSingleStreamUpdate(cbArgs[0], cfg)) {
                                                    return null;
                                                }
                                            }
                                            return cbMethod.invoke(realCb, cbArgs);
                                        });
                                Object[] newParams = params.clone();
                                newParams[1] = wrapped;
                                return orig.invoke(thiz, newParams);
                            } catch (Throwable ignored) {
                            }
                        }
                        return orig.invoke(thiz, params);
                    });
                    if (bk != null) count++;
                }
            }
        }

        if (count > 0) {
            Log.i(TAG, "Hooked " + count + " GraphQLServiceJNI stream/edge methods");
        }
        return count;
    }

    /**
     * Checks if a single GraphQL @stream onUpdate(Tree) payload IS a single blocked NewsFeedEdge
     * (never drops multi-edge container responses—those are filtered element-by-element in TreeJNI[]).
     */
    private boolean shouldDropSingleStreamUpdate(Object tree, ModConfig cfg) {
        IN_FILTER.set(Boolean.TRUE);
        try {
            String type = safeGsTypeName(tree);
            if (type == null) return false;
            String upper = type.toUpperCase(Locale.ROOT);

            Object candidateEdge = null;
            if (upper.contains("NEWSFEEDEDGE") || upper.contains("FEEDUNITEDGE")) {
                candidateEdge = tree;
            } else if (safeGsHasField(tree, FIELD_EDGE)) {
                Object maybeEdge = safeGsGetTree(tree, FIELD_EDGE);
                if (maybeEdge != null) {
                    String et = safeGsTypeName(maybeEdge);
                    if (et != null && (et.contains("FeedEdge") || et.contains("FeedUnitEdge"))) {
                        candidateEdge = maybeEdge;
                    }
                }
            }

            if (candidateEdge == null) return false;

            BlockReason r = classifyGraphServiceItem(candidateEdge, cfg);
            if (r.isBlocked()) {
                recordBlocked(r);
                logBlockedSample(r, candidateEdge, "GQL-stream");
                return true;
            }
            logAllowedSample(candidateEdge, "GQL-stream");
            return false;
        } catch (Throwable ignored) {
            return false;
        } finally {
            IN_FILTER.set(Boolean.FALSE);
        }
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
                String t = safeGsTypeName(item);
                if (t != null && (t.contains("NewsFeedEdge") || t.contains("FeedUnitEdge"))) {
                    logAllowedSample(item, "TreeJNI[]");
                }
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

        // Fast-path evaluation first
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

        // Deep nested-fragment inspection ONLY for NewsFeedEdge / GraphQLFeedUnitEdge / Story
        // Catches ads whose sponsored_data / SponsoredData / ad_id sits inside a nested GraphService fragment.
        if (isFeedEdge || "Story".equals(itemType)) {
            BlockReason deepReason = inspectDeepDebugTree(item, surface, cfg);
            if (deepReason.isBlocked()) {
                return deepReason;
            }
        }

        return BlockReason.NONE;
    }

    /**
     * Inspects native GraphService tree dump on NewsFeedEdge/Story to catch ads hidden inside
     * nested GraphQL fragments (e.g. SponsoredData, ad_id, ad_client_token, sponsored_impression_url).
     */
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
                || dbg.contains("category: SPONSORED");

        boolean promoted = dbg.contains("is_promoted: true")
                || dbg.contains("\"is_promoted\":true")
                || dbg.contains("boosted_component: {")
                || dbg.contains("\"category\":\"PROMOTION\"")
                || dbg.contains("category: PROMOTION");

        boolean suggested = dbg.contains("\"category\":\"ENGAGEMENT\"")
                || dbg.contains("category: ENGAGEMENT")
                || dbg.contains("SUGGESTED_FOR_YOU");

        boolean affiliate = dbg.contains("affiliate_disclosure")
                || dbg.contains("AffiliateStory")
                || dbg.contains("shop_now_affiliate");

        boolean pymk = dbg.contains("PeopleYouMayKnow");

        boolean groupPost = cfg.blockGroupPosts && dbg.contains("__typename: Group")
                || (cfg.blockGroupPosts && dbg.contains("\"__typename\":\"Group\""));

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
            String t = gsTreeJniClass != null && gsTreeJniClass.isInstance(item)
                    ? safeGsTypeName(item) : item.getClass().getSimpleName();
            Log.i(TAG, "Blocked #" + count + " [" + reason + "] via=" + src + " type=" + t);
        }
    }

    private void logAllowedSample(Object item, String src) {
        if (allowedSampleLogs.get() >= 15) return;
        int idx = allowedSampleLogs.incrementAndGet();
        if (idx > 15) return;
        String cat = readEdgeCategory(item);
        Object node = readEdgeNode(item);
        String nt = node != null ? safeGsTypeName(node) : safeGsTypeName(item);
        String dbg = safeGsDebugString(item);
        String dbgSnippet = dbg != null ? dbg.substring(0, Math.min(180, dbg.length())).replace('\n', ' ') : "null";
        Log.d(TAG, "Allowed #" + idx + " via=" + src + " cat=" + cat + " nodeType=" + nt + " dbg=" + dbgSnippet);
    }

    private String safeGsDebugString(Object obj) {
        if (gsToDebugString == null) return null;
        try {
            if (gsIsValid != null && !Boolean.TRUE.equals(gsIsValid.invoke(obj))) {
                return null;
            }
            return (String) gsToDebugString.invoke(obj);
        } catch (Throwable ignored) {
            return null;
        }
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
