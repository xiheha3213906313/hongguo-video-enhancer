package dev.hongguo.enhancer;

enum UpscaleModel {
    NONE(0, "原画"),
    FSR_1(1, "FSR 1"),
    FSRCNN(2, "FSRCNN"),
    LIVE_ACTION_BALANCED(3, "真人超分 · 均衡"),
    LIVE_ACTION_QUALITY(4, "真人超分 · 高画质"),
    REMOTE_RTX(5, "NVIDIA RTX VSR 1.8.2 · Mode 16 · Mac"),
    REMOTE_APPLE(6, "Apple VideoToolbox 低延迟超分 · Mac"),
    REMOTE_AUTO(7, "自动选择 Mac 模型"),
    REMOTE_DIRECT(8, "直通 · Mac（诊断）");

    final int storedValue;
    final String label;

    UpscaleModel(int storedValue, String label) {
        this.storedValue = storedValue;
        this.label = label;
    }

    boolean isLiveAction() {
        return this == LIVE_ACTION_BALANCED || this == LIVE_ACTION_QUALITY;
    }

    boolean isRemote() { return storedValue >= 5; }

    static UpscaleModel fromStoredValue(int value) {
        return switch (value) {
            case 0 -> NONE;
            case 2 -> FSRCNN;
            case 3 -> LIVE_ACTION_BALANCED;
            case 4 -> LIVE_ACTION_QUALITY;
            case 5 -> REMOTE_RTX;
            case 6 -> REMOTE_APPLE;
            case 7 -> REMOTE_AUTO;
            case 8 -> REMOTE_DIRECT;
            default -> FSR_1;
        };
    }
}
