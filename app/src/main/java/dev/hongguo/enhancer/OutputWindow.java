package dev.hongguo.enhancer;

import android.view.Surface;

final class OutputWindow {
    private static boolean loaded;

    static synchronized void load(String apkPath) {
        if (loaded) return;
        try {
            System.loadLibrary("hongguosr_window");
        } catch (UnsatisfiedLinkError missingFromClassLoader) {
            // LSPosed can load the Java entry through a class loader with no native search path.
            try {
                System.load(apkPath + "!/lib/arm64-v8a/libhongguosr_window.so");
            } catch (UnsatisfiedLinkError failure) {
                failure.addSuppressed(missingFromClassLoader);
                throw failure;
            }
        }
        loaded = true;
    }

    static native int setBufferSize(Surface surface, int width, int height);

    private OutputWindow() {}
}
