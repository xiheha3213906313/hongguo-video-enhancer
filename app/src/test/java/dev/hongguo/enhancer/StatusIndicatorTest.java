package dev.hongguo.enhancer;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

public final class StatusIndicatorTest {
    private static final Resolution.Size SOURCE = new Resolution.Size(960, 540);
    private static final Resolution.Size WINDOW = new Resolution.Size(1920, 1080);

    @Test public void skipsInvalidTransformsDuringWindowTransitions() {
        org.junit.Assert.assertTrue(StatusIndicator.Layout.fullFrame(WINDOW).valid());
        org.junit.Assert.assertFalse(new StatusIndicator.Layout(0, 0, 0, 0, 0, 0,
                0, 0, 320, 480, 1, 11, 12).valid());
        org.junit.Assert.assertFalse(new StatusIndicator.Layout(1, 0, Float.NaN, 0, 1, 0,
                0, 0, 320, 480, 1, 11, 12).valid());
    }

    @Test public void distinguishesFramesThatOnlySharpenResizeOrPassThrough() {
        assertEquals("原画", compact(VideoAlgorithm.ORIGINAL));
        assertEquals("锐化", compact(VideoAlgorithm.RCAS));
        assertEquals("缩放", compact(VideoAlgorithm.RESIZE));
        assertEquals("原尺寸", compact(VideoAlgorithm.IDENTITY));
    }

    @Test public void labelsTheExecutedModelAndTheCurrentOutputChain() {
        assertEquals("FSR 1", compact(VideoAlgorithm.FSR));
        assertEquals("EASU", compact(VideoAlgorithm.EASU));
        assertEquals("FSRCNN 4×", compact(VideoAlgorithm.FSRCNN_4X));
        List<Resolution.Size> stages = List.of(SOURCE, new Resolution.Size(3840, 2160));
        assertEquals("FSRCNN-small 4×\n960×540 → 3840×2160 → 1920×1080",
                StatusIndicator.label(VideoAlgorithm.FSRCNN_4X, SOURCE, stages, WINDOW, null, true));
    }

    @Test public void detailedMetricsDescribeSubmittedFrames() {
        FrameMetrics.Sample metrics = new FrameMetrics.Sample(31, 30, 2, 4, 7);
        assertEquals("原画\n960×540 → 1920×1080\nSubmit 30.0 FPS · ~2 dropped\nAvg 4.0 ms · P95 7.0 ms",
                StatusIndicator.label(VideoAlgorithm.ORIGINAL, SOURCE, List.of(), WINDOW, metrics, true));
    }

    private static String compact(VideoAlgorithm algorithm) {
        return StatusIndicator.label(algorithm, SOURCE, List.of(), WINDOW, null, false);
    }
}
