package id.fbclean;

import android.util.Log;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * JNI bridge registered directly by libfbclean_zygisk.so via RegisterNatives.
 */
public final class NativeBridge {
    private static final String TAG = "FBClean";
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

    public static final class HookBox {
        private final boolean isStatic;
        private final MethodCallback callback;
        private volatile Method backup;

        HookBox(boolean isStatic, MethodCallback callback) {
            this.isStatic = isStatic;
            this.callback = callback;
        }

        void setBackup(Method backup) {
            this.backup = backup;
            if (backup != null) {
                backup.setAccessible(true);
            }
        }

        // Exact signature required by lsplant::Hook: public Object callback(Object[] args)
        public Object handleHooked(Object[] rawArgs) throws Throwable {
            Object thiz;
            Object[] params;
            if (isStatic) {
                thiz = null;
                params = rawArgs == null ? new Object[0] : rawArgs;
            } else {
                thiz = (rawArgs != null && rawArgs.length > 0) ? rawArgs[0] : null;
                if (rawArgs == null || rawArgs.length <= 1) {
                    params = new Object[0];
                } else {
                    params = new Object[rawArgs.length - 1];
                    System.arraycopy(rawArgs, 1, params, 0, params.length);
                }
            }
            return callback.invoke(thiz, params, backup);
        }
    }

    public static Method hook(Member target, MethodCallback callback) {
        if (target == null || callback == null) return null;
        try {
            boolean isStatic = Modifier.isStatic(target.getModifiers());
            HookBox box = new HookBox(isStatic, callback);
            Method backup = nativeHookMethod(target, box, HOOK_BOX_CALLBACK);
            if (backup == null) {
                Log.w(TAG, "LSPlant hook returned null for " + target);
                return null;
            }
            box.setBackup(backup);
            PINNED_HOOKS.add(box);
            return backup;
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking " + target, t);
            return null;
        }
    }

    public static native Method nativeHookMethod(Member target, Object hookerObject, Method callbackMethod);
    public static native boolean nativeUnhookMethod(Member target);
    public static native boolean nativeDeoptimizeMethod(Member method);

    public static native String nativeScanDexPaths(
            String[] paths,
            String[] classKeys,
            String[][] classStrings,
            String[] methodKeys,
            String[][] methodStrings);
}
