package dev.hongguo.enhancer;

import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaDescrambler;
import android.media.MediaFormat;
import android.view.Surface;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;

/** Android codec callbacks. Only successful operations change playback ownership. */
final class CodecObserver {
    interface Listener {
        Surface configuring(Surface surface, PlaybackFormat format);
        void configured(MediaCodec codec, Surface surface, PlaybackFormat format);
        void started(MediaCodec codec);
        boolean observes(MediaCodec codec);
        void outputFormat(MediaCodec codec, PlaybackFormat format);
        Surface changingSurface(MediaCodec codec, Surface surface);
        void outputSurface(MediaCodec codec, Surface surface);
        void flushed(MediaCodec codec);
        void ended(MediaCodec codec);
    }

    private static final String FORMAT = "hongguo.decoder.format";

    static void install(Listener listener) {
        hook("configure", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                // Both public overloads delegate to a private configure that no longer has the descrambler.
                if (!Modifier.isPublic(param.method.getModifiers()) || param.args.length < 4
                        || !(param.args[0] instanceof MediaFormat format)
                        || !(param.args[1] instanceof Surface display)) return;
                Object flags = param.args[2] instanceof Integer ? param.args[2] : param.args[3];
                if (flags instanceof Integer mode && (mode & MediaCodec.CONFIGURE_FLAG_ENCODE) != 0) return;
                String mime = CodecMetadata.mime(format);
                if (mime != null && !mime.startsWith("video/")) return;
                boolean secure;
                try {
                    secure = ((MediaCodec) param.thisObject).getName().endsWith(".secure");
                } catch (RuntimeException unavailable) {
                    secure = true;
                }
                for (Object value : param.args) {
                    if (value instanceof MediaCrypto || value instanceof MediaDescrambler) secure = true;
                }
                PlaybackFormat metadata = CodecMetadata.read(format, secure);
                param.setObjectExtra(FORMAT, metadata);
                param.args[1] = listener.configuring(display, metadata);
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.getObjectExtra(FORMAT) instanceof PlaybackFormat metadata
                        && param.args[1] instanceof Surface surface) {
                    listener.configured((MediaCodec) param.thisObject, surface, metadata);
                }
            }
        });
        hook("start", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable()) listener.started((MediaCodec) param.thisObject);
            }
        });
        hook("getOutputFormat", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.getResult() instanceof MediaFormat format
                        && listener.observes((MediaCodec) param.thisObject)) {
                    listener.outputFormat((MediaCodec) param.thisObject, CodecMetadata.read(format, false));
                }
            }
        });
        // Synchronous clients can ignore the format-change notification entirely.
        hook("dequeueOutputBuffer", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (param.hasThrowable() || !(param.getResult() instanceof Integer code)
                        || code != MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) return;
                MediaCodec codec = (MediaCodec) param.thisObject;
                if (!listener.observes(codec)) return;
                try {
                    // The getOutputFormat hook above sees the returned format.
                    codec.getOutputFormat();
                } catch (IllegalStateException stopped) {
                    // A concurrent reset/stop can invalidate the notification.
                }
            }
        });
        // Asynchronous clients receive a MediaFormat directly, without calling getOutputFormat.
        Set<Method> callbacks = new HashSet<>();
        hook("setCallback", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length == 0 || !(param.args[0] instanceof MediaCodec.Callback callback)) return;
                observeCallback(callback, callbacks, listener);
            }
        });
        hook("setOutputSurface", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length == 1 && param.args[0] instanceof Surface surface) {
                    param.args[0] = listener.changingSurface((MediaCodec) param.thisObject, surface);
                }
            }

            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && param.args.length == 1 && param.args[0] instanceof Surface surface) {
                    listener.outputSurface((MediaCodec) param.thisObject, surface);
                }
            }
        });
        hook("flush", new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable()) listener.flushed((MediaCodec) param.thisObject);
            }
        });
        XC_MethodHook release = new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable()) listener.ended((MediaCodec) param.thisObject);
            }
        };
        for (String method : new String[]{"stop", "release", "reset"}) hook(method, release);
    }

    private static void observeCallback(MediaCodec.Callback callback, Set<Method> callbacks, Listener listener) {
        Class<?> type = callback.getClass();
        if (type.getClassLoader() == CodecObserver.class.getClassLoader()) return;
        try {
            Method method = type.getMethod("onOutputFormatChanged", MediaCodec.class, MediaFormat.class);
            synchronized (callbacks) {
                if (callbacks.contains(method)) return;
                XposedBridge.hookMethod(method, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (param.args[0] instanceof MediaCodec codec && listener.observes(codec)
                                && param.args[1] instanceof MediaFormat format) {
                            listener.outputFormat(codec, CodecMetadata.read(format, false));
                        }
                    }
                });
                callbacks.add(method);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            Diagnostics.warning("MediaCodec output format callback unavailable", unavailable);
        }
    }

    private static void hook(String name, XC_MethodHook callback) {
        ModuleEntry.optional("MediaCodec." + name, () -> XposedBridge.hookAllMethods(MediaCodec.class, name, callback));
    }

    private CodecObserver() {}
}
