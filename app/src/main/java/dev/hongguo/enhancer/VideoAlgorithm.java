package dev.hongguo.enhancer;

enum VideoAlgorithm {
    ORIGINAL("原画", "原画"),
    FSR("FSR 1", "FSR 1"),
    EASU("FSR 1 EASU", "EASU"),
    FSRCNNX("FSRCNNX 2×", "FSRCNNX 2×"),
    FSRCNN_3X("FSRCNN-small 3×", "FSRCNN 3×"),
    FSRCNN_4X("FSRCNN-small 4×", "FSRCNN 4×"),
    LIVE_ACTION_BALANCED("真人超分 · 均衡 2×", "真人均衡 2×"),
    LIVE_ACTION_QUALITY("真人超分 · 高画质 2×", "真人高画质 2×"),
    LIVE_ACTION_BALANCED_EASU("真人超分 · 均衡 2× + EASU", "真人均衡 + EASU"),
    LIVE_ACTION_QUALITY_EASU("真人超分 · 高画质 2× + EASU", "真人高画质 + EASU"),
    RCAS("锐化（RCAS）", "锐化"),
    RESIZE("缩放", "缩放"),
    IDENTITY("原尺寸", "原尺寸"),
    REMOTE_RTX("NVIDIA RTX VSR 1.8.2 · High Bitrate Low（Mode 16）· Mac", "RTX VSR 1.8.2 Mode 16"),
    REMOTE_APPLE("Apple VideoToolbox 低延迟超分 · Mac", "Apple VideoToolbox 超分"),
    REMOTE_PASSTHROUGH("直通 · Mac", "直通 · Mac"),
    REMOTE_FALLBACK("FSR 1 · 手机", "FSR 1 · 手机");

    final String label;
    final String shortLabel;

    VideoAlgorithm(String label, String shortLabel) {
        this.label = label;
        this.shortLabel = shortLabel;
    }

    boolean isLiveAction() {
        return this == LIVE_ACTION_BALANCED || this == LIVE_ACTION_QUALITY
                || this == LIVE_ACTION_BALANCED_EASU || this == LIVE_ACTION_QUALITY_EASU;
    }
}
