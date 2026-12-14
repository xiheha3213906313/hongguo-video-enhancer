package dev.hongguo.enhancer;

/** Validated video metadata, kept independent of Android for deterministic protocol tests. */
record PlaybackFormat(Resolution.Size size, long interval, boolean restricted, boolean sdr) {
    static PlaybackFormat of(int width, int height, int left, int top, int right, int bottom,
                             double fps, boolean protectedOrHdr, boolean explicitSdr) {
        Resolution.Size size = null;
        if (width > 0 && height > 0 && width <= 16384 && height <= 16384) {
            // MediaCodec uses inclusive crop coordinates. Ignore incomplete or malformed rectangles.
            if (left >= 0 && top >= 0 && right >= left && bottom >= top && right < width && bottom < height) {
                width = right - left + 1;
                height = bottom - top + 1;
            }
            size = new Resolution.Size(width, height);
        }
        long interval = fps >= 10 && fps <= 240 ? Math.round(1_000_000_000d / fps) : 0;
        return new PlaybackFormat(size, interval, protectedOrHdr, explicitSdr && !protectedOrHdr);
    }

    PlaybackFormat updated(PlaybackFormat next) {
        boolean blocked = restricted || next.restricted;
        return new PlaybackFormat(next.size != null ? next.size : size,
                next.interval != 0 ? next.interval : interval, blocked, !blocked && (sdr || next.sdr));
    }
}
