package dev.hongguo.enhancer;

import android.util.Log;
import android.view.Surface;
import android.view.SurfaceHolder;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public final class ModuleEntry implements IXposedHookLoadPackage, IXposedHookZygoteInit {
    static final String TAG = "HongguoSR";
    static final String ENGINE = "com.ss.ttvideoengine.TTVideoEngineImpl";
    static final String PLAYER = "com.ss.ttm.player.TTPlayer";
    static final String VIDEO_SURFACE = "com.ss.texturerender.VideoSurface";
    static final String VIDEO_SURFACE_TEXTURE = "com.ss.texturerender.VideoSurfaceTexture";
    private String apkPath;

    @Override public void initZygote(StartupParam param) {
        apkPath = param.modulePath;
    }

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam app) {
        if (!Settings.TARGET.equals(app.packageName) || !Settings.TARGET.equals(app.processName)) return;
        Diagnostics.info("module loaded version=" + BuildConfig.VERSION_NAME + " probe="
                + BuildConfig.PROBE_ONLY + " sdk=" + android.os.Build.VERSION.SDK_INT);
        if (BuildConfig.PROBE_ONLY) {
            AudioClockProbe.install();
            observe(app.classLoader, ENGINE, "setSurface", "setSurfaceSync", "setSurfaceHolder",
                    "_doSetPlayerSurface", "_doSetPlayerSurfaceTimeOut", "_doSetSurfaceTimeOut",
                    "_doExternalWindowUseSurface", "_doSetWindowClient", "setDisplayVideoSize");
            observe(app.classLoader, PLAYER, "setVideoSurface", "setVideoSurfaceTimeOut", "start");
            observe(app.classLoader, VIDEO_SURFACE, "updateRenderSurface", "resetSurface", "release");
            observe(app.classLoader, VIDEO_SURFACE_TEXTURE, "updateSurface", "resetSurface");
            observe(app.classLoader, NativePlaybackWindow.CLASS_NAME, "bindPlayer", "onNewWindowAvailable",
                    "onWindowDestroyed");
        } else if (apkPath != null) {
            new PlaybackHooks(app.classLoader, apkPath);
        }
    }

    private void observe(ClassLoader loader, String name, String... methods) {
        Class<?> type = XposedHelpers.findClassIfExists(name, loader);
        if (type == null) {
            Diagnostics.warning("probe class unavailable: " + name, null);
            return;
        }
        for (String method : methods) {
            XposedBridge.hookAllMethods(type, method, new XC_MethodHook() {
                @Override protected void beforeHookedMethod(MethodHookParam param) {
                    StringBuilder line = new StringBuilder(type.getSimpleName()).append('.').append(method)
                            .append(" owner=").append(System.identityHashCode(param.thisObject));
                    for (Object arg : param.args) {
                        if (arg instanceof Surface surface) {
                            line.append(" surface=").append(System.identityHashCode(surface))
                                    .append('/').append(surface.isValid())
                                    .append('/').append(surface.getClass().getName());
                        } else if (arg instanceof SurfaceHolder holder) {
                            line.append(" holder surface=").append(System.identityHashCode(holder.getSurface()))
                                    .append(' ').append(holder.getSurfaceFrame().width()).append('×')
                                    .append(holder.getSurfaceFrame().height());
                        } else if (arg instanceof Number || arg instanceof Boolean) {
                            line.append(' ').append(arg);
                        }
                    }
                    Diagnostics.info(line.toString());
                }
            });
        }
    }
}
