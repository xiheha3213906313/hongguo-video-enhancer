package dev.hongguo.enhancer;

import android.media.MediaCodecInfo;
import android.media.MediaFormat;

/** MediaFormat reader shared by synchronous and asynchronous decoders. */
final class CodecMetadata {
    static String mime(MediaFormat format) {
        try { return format.getString(MediaFormat.KEY_MIME); }
        catch (RuntimeException absent) { return null; }
    }

    private static int integer(MediaFormat format, String key, int fallback) {
        try { return format.containsKey(key) ? format.getInteger(key) : fallback; }
        catch (RuntimeException absent) { return fallback; }
    }

    static PlaybackFormat read(MediaFormat format, boolean secure) {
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

    private CodecMetadata() {}
}
