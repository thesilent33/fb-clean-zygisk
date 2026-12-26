package id.fbclean;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.util.Log;

import id.fbclean.config.ConfigStore;
import id.fbclean.dex.DexCacheSchema;
import id.fbclean.dex.DexTargetResolver;
import id.fbclean.hooks.AdFilterHooks;
import id.fbclean.ui.MenuDialogHook;

import java.lang.reflect.Method;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java entry point invoked by zygisk_entry.cpp via InMemoryDexClassLoader.
 * Hooks AFTER Instrumentation.callApplicationOnCreate so Facebook's dextricks/Superpack
 * finishes unpacking secondary DEX files before DexKit scans them.
 */
public final class ModMain {
    private static final String TAG = "FBClean";
    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean SCAN_RUNNING = new AtomicBoolean(false);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fbclean-dexkit");
        t.setDaemon(true);
        return t;
    });

    private static volatile String pendingRestoredConfigJson;
    private static volatile Application hostApp;
    private static volatile ClassLoader activeAppClassLoader;
    private static volatile ConfigStore configStore;
    private static volatile DexTargetResolver resolver;
    private static volatile AdFilterHooks adHooks;

    private ModMain() {}

    /**
     * Called from postAppSpecialize right after RegisterNatives succeeds.
     */
    public static void bootstrap(String restoredConfigJson) {
        pendingRestoredConfigJson = restoredConfigJson;
        try {
            Method callAppOnCreate = Instrumentation.class.getDeclaredMethod(
                    "callApplicationOnCreate", Application.class);
            Method backup = NativeBridge.hook(callAppOnCreate, (thiz, params, orig) -> {
                // Execute FacebookApplication.onCreate() FIRST so dextricks finishes unpacking Superpack.
                Object ret = orig.invoke(thiz, params);
                if (params != null && params.length > 0 && params[0] instanceof Application) {
                    onApplicationCreated((Application) params[0]);
                }
                return ret;
            });
            if (backup != null) {
                Log.i(TAG, "Hooked Instrumentation.callApplicationOnCreate successfully");
            } else {
                Log.e(TAG, "Failed hooking Instrumentation.callApplicationOnCreate");
            }
        } catch (Throwable t) {
            Log.e(TAG, "bootstrap() failed", t);
        }
    }

    private static void onApplicationCreated(Application app) {
        if (!INITIALIZED.compareAndSet(false, true)) return;
        hostApp = app;
        activeAppClassLoader = app.getClassLoader();
        Log.i(TAG, "Application created: " + app.getClass().getName()
                + " (CL=" + activeAppClassLoader.getClass().getName() + ")");

        try {
            configStore = new ConfigStore(app, pendingRestoredConfigJson);
            pendingRestoredConfigJson = null;

            resolver = new DexTargetResolver(app);
            adHooks = new AdFilterHooks(configStore);

            MenuDialogHook menuHook = new MenuDialogHook(
                    configStore,
                    resolver,
                    adHooks,
                    ModMain::onMainTabActivityReady,
                    ModMain::triggerForceRescan
            );
            menuHook.install(app);

            triggerScanAsync(false);
        } catch (Throwable t) {
            Log.e(TAG, "onApplicationCreated initialization failed", t);
        }
    }

    private static void onMainTabActivityReady(Activity activity) {
        if (activity != null && activity.getClassLoader() != null) {
            activeAppClassLoader = activity.getClassLoader();
            Log.i(TAG, "Updated active ClassLoader from FbMainTabActivity: "
                    + activeAppClassLoader.getClass().getName());
        }
        DexCacheSchema latest = resolver != null ? resolver.getLatestCache() : null;
        if (latest == null || latest.scannedDexCount <= 1) {
            Log.i(TAG, "Triggering post-FbMainTabActivity fallback DexKit scan");
            triggerScanAsync(true);
        } else if (adHooks != null && activeAppClassLoader != null) {
            adHooks.onTargetsResolved(activeAppClassLoader, latest);
        }
    }

    private static void triggerForceRescan() {
        if (resolver != null) {
            resolver.clearCache();
            triggerScanAsync(true);
        }
    }

    private static void triggerScanAsync(boolean forceRescan) {
        if (!SCAN_RUNNING.compareAndSet(false, true)) return;
        WORKER.execute(() -> {
            try {
                DexCacheSchema cache = resolver.resolveOrLoadCache(forceRescan);
                ClassLoader cl = activeAppClassLoader != null
                        ? activeAppClassLoader
                        : (hostApp != null ? hostApp.getClassLoader() : null);
                if (cl != null && adHooks != null) {
                    adHooks.onTargetsResolved(cl, cache);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Background DexKit scan failed", t);
            } finally {
                SCAN_RUNNING.set(false);
            }
        });
    }
}
