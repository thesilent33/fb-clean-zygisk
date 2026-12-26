package id.fbclean.hooks;

import android.util.Log;

import id.fbclean.config.ConfigStore;
import id.fbclean.dex.DexCacheSchema;
import id.fbclean.filter.FeedFilterEngine;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates ad/clutter filtering hooks and tracks live blocked counters.
 * Phase 1 verifies resolved DEX targets on-device; Phase 2 attaches incremental 2a/2b/2c hooks here.
 */
public final class AdFilterHooks {
    private static final String TAG = "FBClean";

    private final ConfigStore configStore;
    private final AtomicInteger activeHookCount = new AtomicInteger(0);
    private final AtomicLong totalBlockedCount = new AtomicLong(0);
    private final Map<FeedFilterEngine.BlockReason, AtomicLong> reasonCounters =
            new EnumMap<>(FeedFilterEngine.BlockReason.class);

    public AdFilterHooks(ConfigStore configStore) {
        this.configStore = configStore;
        for (FeedFilterEngine.BlockReason r : FeedFilterEngine.BlockReason.values()) {
            reasonCounters.put(r, new AtomicLong(0));
        }
    }

    public int getActiveHookCount() {
        return activeHookCount.get();
    }

    public long getTotalBlockedCount() {
        return totalBlockedCount.get();
    }

    public void recordBlocked(FeedFilterEngine.BlockReason reason) {
        if (reason == null || !reason.isBlocked()) return;
        totalBlockedCount.incrementAndGet();
        AtomicLong counter = reasonCounters.get(reason);
        if (counter != null) counter.incrementAndGet();
    }

    /**
     * Evaluates resolved targets from DexKit and attaches active hooks.
     * In Phase 1, verifies class reachability via Facebook's live ClassLoader without risking blank feeds.
     */
    public synchronized void onTargetsResolved(ClassLoader appClassLoader, DexCacheSchema cache) {
        if (appClassLoader == null || cache == null) return;
        int verified = 0;
        for (Map.Entry<String, java.util.List<String>> entry : cache.classes.entrySet()) {
            if (entry.getValue() == null || entry.getValue().isEmpty()) continue;
            String firstDesc = entry.getValue().get(0);
            String className = descriptorToClassName(firstDesc);
            if (className == null) continue;
            try {
                appClassLoader.loadClass(className);
                verified++;
            } catch (Throwable t) {
                Log.w(TAG, "Could not load candidate class " + className + " for " + entry.getKey());
            }
        }
        Log.i(TAG, "AdFilterHooks ready: verified " + verified + " target classes, "
                + configStore.getConfig().countEnabledAdToggles() + "/13 ad toggles enabled");
    }

    public static String descriptorToClassName(String descriptor) {
        if (descriptor == null || descriptor.length() < 3) return null;
        if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
            return descriptor.substring(1, descriptor.length() - 1).replace('/', '.');
        }
        return descriptor.replace('/', '.');
    }
}
