package dev.hongguo.enhancer;

enum VideoAlgorithm {
    ORIGINAL("Original", ""),
    FSR("FSR 1", "FSR 1"),
    EASU("FSR 1 EASU", "EASU"),
    FSRCNNX("FSRCNNX 2×", "FSRCNNX 2×"),
    FSRCNN_3X("FSRCNN-small 3×", "FSRCNN 3×"),
    FSRCNN_4X("FSRCNN-small 4×", "FSRCNN 4×"),
    RCAS("RCAS", "RCAS"),
    RESIZE("Resize", "Resize"),
    IDENTITY("Native size", "");

    final String label;
    final String shortLabel;

    VideoAlgorithm(String label, String shortLabel) {
        this.label = label;
        this.shortLabel = shortLabel;
    }
}
