package dev.hongguo.enhancer;

enum UpscaleModel {
    NONE(0, "原画"),
    FSR_1(1, "FSR 1"),
    FSRCNN(2, "FSRCNN"),
    LIVE_ACTION_BALANCED(3, "真人超分 · 均衡"),
    LIVE_ACTION_QUALITY(4, "真人超分 · 高画质");

    final int storedValue;
    final String label;

    UpscaleModel(int storedValue, String label) {
        this.storedValue = storedValue;
        this.label = label;
    }

    boolean isLiveAction() {
        return this == LIVE_ACTION_BALANCED || this == LIVE_ACTION_QUALITY;
    }

    static UpscaleModel fromStoredValue(int value) {
        return switch (value) {
            case 0 -> NONE;
            case 2 -> FSRCNN;
            case 3 -> LIVE_ACTION_BALANCED;
            case 4 -> LIVE_ACTION_QUALITY;
            default -> FSR_1;
        };
    }
}
