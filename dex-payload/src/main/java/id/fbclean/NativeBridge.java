package id.fbclean;

import android.util.Log;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * JNI bridge registered directly by libfbclean_zygisk.so via RegisterNatives.
 * Guarantees race-free backup publication and clean InvocationTargetException unwrapping.
 */
public final class NativeBridge {
    private static final String TAG = "FBClean";
    private static final Object[] EMPTY_ARGS = new Object[0];
    private static final Method HOOK_BOX_CALLBACK;
    private static final List<HookBox> PINNED_HOOKS = Collections.synchronizedList(new ArrayList<>());

    static {
        try {
            HOOK_BOX_CALLBACK = HookBox.class.getDeclaredMethod("handleHooked", Object[].class);
        } catch (NoSuchMethodException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private NativeBridge() {}

    public interface MethodCallback {
        Object invoke(Object thiz, Object[] params, Method backup) throws Throwable;
    }

    public static Object invokeBackup(Method backup, Object thiz, Object[] params) throws Throwable {
        try {
            return backup.invoke(thiz, params);
        } catch (InvocationTargetException ite) {
            Throwable cause = ite.getTargetException();
            throw (cause != null) ? cause : ite;
        }
    }

    public static final class HookBox {
        private final boolean isStatic;
        private final MethodCallback callback;
        private final CountDownLatch backupReady = new CountDownLatch(1);
        private volatile Method backup;

        HookBox(boolean isStatic, MethodCallback callback) {
            this.isStatic = isStatic;
            this.callback = callback;
        }

        void setBackup(Method backup) {
            if (backup != null) {
                backup.setAccessible(true);
            }
            this.backup = backup;
            backupReady.countDown();
        }

        private Method awaitBackup() {
            Method b = this.backup;
            if (b != null) return b;
            try {
                backupReady.await(200L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            return this.backup;
        }

        // Exact signature required by lsplant::Hook: public Object callback(Object[] args)
        public Object handleHooked(Object[] rawArgs) throws Throwable {
            Method b = this.backup;
            if (b == null) {
                b = awaitBackup();
                if (b == null) return null;
            }

            Object thiz;
            Object[] params;
            if (isStatic) {
                thiz = null;
                params = (rawArgs == null || rawArgs.length == 0) ? EMPTY_ARGS : rawArgs;
            } else {
                thiz = (rawArgs != null && rawArgs.length > 0) ? rawArgs[0] : null;
                if (rawArgs == null || rawArgs.length <= 1) {
                    params = EMPTY_ARGS;
                } else {
                    params = new Object[rawArgs.length - 1];
                    System.arraycopy(rawArgs, 1, params, 0, params.length);
                }
            }
            try {
                return callback.invoke(thiz, params, b);
            } catch (InvocationTargetException ite) {
                Throwable cause = ite.getTargetException();
                throw (cause != null) ? cause : ite;
            }
        }
    }

    public static Method hook(Member target, MethodCallback callback) {
        if (target == null || callback == null) return null;
        boolean isStatic = Modifier.isStatic(target.getModifiers());
        HookBox box = new HookBox(isStatic, callback);
        Method backup = null;
        try {
            backup = nativeHookMethod(target, box, HOOK_BOX_CALLBACK);
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking " + target, t);
        } finally {
            box.setBackup(backup);
        }
        if (backup == null) {
            Log.w(TAG, "LSPlant hook returned null for " + target);
            return null;
        }
        PINNED_HOOKS.add(box);
        return backup;
    }

    public static native Method nativeHookMethod(Member target, Object hookerObject, Method callbackMethod);
    public static native boolean nativeUnhookMethod(Member target);
    public static native boolean nativeDeoptimizeMethod(Member method);

    public static native byte[] nativeScanDexPaths(
            String[] paths,
            String[] classKeys,
            String[][] classStrings,
            String[] methodKeys,
            String[][] methodStrings);
}
