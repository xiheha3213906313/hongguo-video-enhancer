package dev.hongguo.enhancer;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCrypto;
import android.media.MediaDescrambler;
import android.media.MediaFormat;
import android.view.Surface;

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
        void outputSurface(MediaCodec codec, Surface surface);
        void flushed(MediaCodec codec);
        void ended(MediaCodec codec);
    }

    private static final String FORMAT = "hongguo.decoder.format";

    static void install(Listener listener) {
        hook("configure", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (param.args.length < 3 || !(param.args[0] instanceof MediaFormat format)
                        || !(param.args[1] instanceof Surface display)) return;
                if (param.args.length >= 4 && param.args[3] instanceof Integer flags
                        && (flags & MediaCodec.CONFIGURE_FLAG_ENCODE) != 0) return;
                String mime = mime(format);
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
                PlaybackFormat metadata = read(format, secure);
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
                    listener.outputFormat((MediaCodec) param.thisObject, read(format, false));
                }
            }
        });
        hook("setOutputSurface", new XC_MethodHook() {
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

    private static void hook(String name, XC_MethodHook callback) {
        ModuleEntry.optional("MediaCodec." + name, () -> XposedBridge.hookAllMethods(MediaCodec.class, name, callback));
    }

    private static String mime(MediaFormat format) {
        try { return format.getString(MediaFormat.KEY_MIME); }
        catch (RuntimeException absent) { return null; }
    }

    private static int integer(MediaFormat format, String key, int fallback) {
        try { return format.containsKey(key) ? format.getInteger(key) : fallback; }
        catch (RuntimeException absent) { return fallback; }
    }

    private static PlaybackFormat read(MediaFormat format, boolean secure) {
        try {
            secure |= format.getFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback);
        } catch (IllegalArgumentException absent) {
            // Most format dictionaries do not contain a secure-playback feature flag.
        } catch (RuntimeException unknown) {
            secure = true;
        }
        int transfer = integer(format, MediaFormat.KEY_COLOR_TRANSFER, 0);
        boolean hdr = transfer == MediaFormat.COLOR_TRANSFER_HLG || transfer == MediaFormat.COLOR_TRANSFER_ST2084
                || integer(format, MediaFormat.KEY_COLOR_STANDARD, 0) == MediaFormat.COLOR_STANDARD_BT2020
                || format.containsKey(MediaFormat.KEY_HDR_STATIC_INFO) || format.containsKey("hdr10-plus-info")
                || "video/dolby-vision".equals(mime(format));
        double fps = integer(format, MediaFormat.KEY_FRAME_RATE, 0);
        if (fps == 0 && format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            try { fps = format.getFloat(MediaFormat.KEY_FRAME_RATE); }
            catch (RuntimeException ignored) { /* Unknown frame rate. */ }
        }
        return PlaybackFormat.of(integer(format, MediaFormat.KEY_WIDTH, 0), integer(format, MediaFormat.KEY_HEIGHT, 0),
                integer(format, "crop-left", -1), integer(format, "crop-top", -1),
                integer(format, "crop-right", -1), integer(format, "crop-bottom", -1), fps,
                secure || hdr, transfer == MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
    }

    private CodecObserver() {}
}
