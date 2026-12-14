package dev.hongguo.enhancer;

import java.nio.ByteBuffer;

/** Negotiated sizes shared by EGL, the two MediaCodecs and START. */
record RemoteSpec(Resolution.Size input, Resolution.Size output, int fps, int model,
                  int uploadMbps, int downloadMbps) {
    static RemoteSpec plan(Resolution.Size source, Resolution.Size target, long interval,
            int model, int profile, int upload, int download) {
        if (profile != 360 && profile != 540 && profile != 720) return null;
        if (source.shortEdge() < 2 || target.shortEdge() < 2 || upload < 0 || upload > 64
                || download < 0 || download > 64) return null;
        Resolution.Size input = fit(source, profile, 2048);
        Resolution.Size output = fit(target, 2 * profile, 4096);
        int fps = interval <= 0 ? 30 : (int) Math.max(10, Math.min(30, Math.round(1_000_000_000d / interval)));
        if (upload == 0) upload = profile <= 360 ? 8 : profile <= 540 ? 12 : 15;
        if (download == 0) download = profile <= 360 ? 15 : profile <= 540 ? 24 : 30;
        return new RemoteSpec(input, output, fps, model, upload, download);
    }

    private static Resolution.Size fit(Resolution.Size size, int shortLimit, int longLimit) {
        double scale = Math.min(1, Math.min((double) shortLimit / size.shortEdge(),
                (double) longLimit / Math.max(size.width(), size.height())));
        Resolution.Size fitted = Resolution.scale(size, scale);
        return new Resolution.Size(Math.max(2, fitted.width() & ~1), Math.max(2, fitted.height() & ~1));
    }

    byte[] start(int codec) {
        return ByteBuffer.allocate(32).putInt(codec).putInt(model)
                .putInt(input.width()).putInt(input.height()).putInt(output.width()).putInt(output.height())
                .putInt(fps).putInt(downloadMbps * 1_000_000).array();
    }
}
