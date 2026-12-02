package dev.hongguo.enhancer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotNull;

public final class FrameMetricsTest {
    @Test public void measuresSubmittedRateAndVisibleTimestampGap() {
        FrameMetrics stats = new FrameMetrics();
        long step = 20_000_000L;
        FrameMetrics.Sample sample = null;
        for (int i = 0; i <= 50; i++) {
            long now = 1 + i * step;
            long pts = now + (i >= 25 ? 2 * step : 0);
            long cost = i < 48 ? 4_000_000L : 12_000_000L;
            sample = stats.record(now, pts, cost, step);
        }
        assertNotNull(sample);
        assertEquals(50f, sample.fps(), .01f);
        assertEquals(2, sample.estimatedDropped());
        assertEquals(12f, sample.p95Ms(), .01f);
    }

    @Test public void resetsAfterIdleInsteadOfAveragingThePause() {
        FrameMetrics stats = new FrameMetrics();
        long step = 20_000_000L;
        for (int i = 0; i <= 50; i++) {
            long now = 1 + i * step;
            stats.record(now, now, 4_000_000L, step);
        }
        long resumed = 10_000_000_001L;
        assertNull(stats.record(resumed, resumed, 8_000_000L, step));
        FrameMetrics.Sample sample = null;
        for (int i = 1; i <= 50; i++) {
            long now = resumed + i * step;
            sample = stats.record(now, now, 8_000_000L, step);
        }
        assertNotNull(sample);
        assertEquals(50f, sample.fps(), .01f);
        assertEquals(8f, sample.avgMs(), .01f);
        assertEquals(0, sample.estimatedDropped());
    }

    @Test public void omitsDropEstimateWithoutAStableCadence() {
        FrameMetrics stats = new FrameMetrics();
        FrameMetrics.Sample sample = null;
        for (int i = 0; i <= 50; i++) {
            sample = stats.record(1 + i * 20_000_000L, 0, 4_000_000L, 0);
        }
        assertNotNull(sample);
        assertEquals(-1, sample.estimatedDropped());
    }
}
