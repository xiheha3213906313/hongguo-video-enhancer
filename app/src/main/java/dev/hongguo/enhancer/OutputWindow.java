package dev.hongguo.enhancer;

import android.os.Build;
import android.os.Process;
import android.view.Surface;

final class OutputWindow {
    private static boolean loaded;

    static synchronized void load(String apkPath) {
        if (loaded) return;
        try {
            System.loadLibrary("hongguosr_window");
        } catch (UnsatisfiedLinkError missingFromClassLoader) {
            // LSPosed can load the Java entry through a class loader with no native search path.
            if (apkPath == null) throw missingFromClassLoader;
            String[] abis = Process.is64Bit() ? Build.SUPPORTED_64_BIT_ABIS : Build.SUPPORTED_32_BIT_ABIS;
            for (String abi : abis) {
                try {
                    System.load(apkPath + "!/lib/" + abi + "/libhongguosr_window.so");
                    loaded = true;
                    return;
                } catch (UnsatisfiedLinkError failure) {
                    missingFromClassLoader.addSuppressed(failure);
                }
            }
            throw missingFromClassLoader;
        }
        loaded = true;
    }

    static native int setBufferSize(Surface surface, int width, int height);

    private OutputWindow() {}
}
