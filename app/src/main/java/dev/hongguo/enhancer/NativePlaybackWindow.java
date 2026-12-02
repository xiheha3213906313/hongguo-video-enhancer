package dev.hongguo.enhancer;

import android.view.Surface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.locks.ReentrantLock;

import de.robv.android.xposed.XposedHelpers;

final class NativePlaybackWindow {
    static final String CLASS_NAME = "com.ss.ttm.player.TTWindowClient";
    final Class<?> type;
    final Method windowAvailable;
    private final Method windowChanged;

    static NativePlaybackWindow find(ClassLoader loader, Class<?> player) {
        Class<?> type = XposedHelpers.findClassIfExists(CLASS_NAME, loader);
        if (type == null) return null;
        Field renderView = XposedHelpers.findFieldIfExists(type, "mRenderView");
        Field lock = XposedHelpers.findFieldIfExists(type, "mLock");
        if (renderView == null || XposedHelpers.findMethodExactIfExists(renderView.getType(), "getSurface") == null
                || lock == null || !ReentrantLock.class.isAssignableFrom(lock.getType())
                || XposedHelpers.findMethodExactIfExists(type, "bindPlayer", player) == null
                || XposedHelpers.findMethodExactIfExists(type, "getTTPlayer") == null
                || XposedHelpers.findMethodExactIfExists(type, "windowDestroyInternal") == null
                || XposedHelpers.findFieldIfExists(type, "mClientType") == null
                || XposedHelpers.findFieldIfExists(type, "mNativeWindowHandle") == null) return null;
        Method available = XposedHelpers.findMethodExactIfExists(type, "onNewWindowAvailable", Surface.class);
        Method changed = XposedHelpers.findMethodExactIfExists(type, "onWindowChanged", int.class, int.class, boolean.class);
        if (available == null || changed == null) return null;
        return new NativePlaybackWindow(type, available, changed);
    }

    private NativePlaybackWindow(Class<?> type, Method available, Method changed) {
        this.type = type;
        windowAvailable = available;
        windowChanged = changed;
    }

    Object player(Object window) {
        Object mode = XposedHelpers.getObjectField(window, "mClientType");
        return mode instanceof Enum<?> value && value.name().equals("TT_PLAYER")
                ? XposedHelpers.callMethod(window, "getTTPlayer") : null;
    }

    Surface surface(Object window) {
        Object view = XposedHelpers.getObjectField(window, "mRenderView");
        Object surface = view == null ? null : XposedHelpers.callMethod(view, "getSurface");
        return surface instanceof Surface output ? output : null;
    }

    long handle(Object window) { return XposedHelpers.getLongField(window, "mNativeWindowHandle"); }

    ReentrantLock lock(Object window) { return (ReentrantLock) XposedHelpers.getObjectField(window, "mLock"); }

    void updateSize(Object window, int width, int height) throws ReflectiveOperationException {
        if (width > 0 && height > 0) windowChanged.invoke(window, width, height, true);
    }
}
