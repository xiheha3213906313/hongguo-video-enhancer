package dev.hongguo.enhancer;

import java.util.Arrays;

final class FrameMetrics {
    static final long IDLE_NS = 1_000_000_000L;
    private static final long MIN_STEP_NS = 4_000_000L;
    private static final long MAX_STEP_NS = 100_000_000L;

    record Sample(int submitted, float fps, int estimatedDropped, float avgMs, float p95Ms) {}

    private final long[] costs = new long[256];
    private long lastSubmitted;
    private long lastPts;
    private long start;
    private long totalCost;
    private long cadence;
    private int matchingGaps;
    private int count;
    private int dropped;
    private Sample current;

    Sample record(long now, long pts, long cost, long nominalCadence) {
        if (lastSubmitted != 0 && now - lastSubmitted >= IDLE_NS) reset();
        lastSubmitted = now;
        if (start == 0) start = now;
        if (lastPts > 0 && pts > 0) addGap(pts - lastPts, nominalCadence);
        lastPts = pts;
        if (count < costs.length) {
            costs[count++] = cost;
            totalCost += cost;
        }
        long duration = now - start;
        if (duration < IDLE_NS) return current;
        Arrays.sort(costs, 0, count);
        current = new Sample(count, (count - 1) * 1_000_000_000f / duration,
                nominalCadence > 0 || matchingGaps >= 6 ? dropped : -1,
                totalCost / (count * 1_000_000f),
                costs[(int) Math.ceil(count * .95) - 1] / 1_000_000f);
        start = now;
        count = 1;
        costs[0] = cost;
        totalCost = cost;
        dropped = 0;
        return current;
    }

    private void addGap(long gap, long nominalCadence) {
        if (gap <= 0 || gap >= IDLE_NS) {
            cadence = 0;
            matchingGaps = 0;
            return;
        }
        if (nominalCadence > 0 || matchingGaps >= 6) {
            long step = nominalCadence > 0 ? nominalCadence : cadence;
            long frames = Math.round(gap / (double) step);
            if (frames >= 2 && frames <= 8 && Math.abs(gap - frames * step) <= step * .16) {
                dropped += (int) frames - 1;
            }
        }
        if (nominalCadence == 0 && gap >= MIN_STEP_NS && gap <= MAX_STEP_NS) {
            if (cadence == 0 || gap < cadence * .84) {
                cadence = gap;
                matchingGaps = 1;
            } else if (Math.abs(gap - cadence) <= cadence * .16) {
                cadence = (cadence * 7 + gap) / 8;
                matchingGaps = Math.min(6, matchingGaps + 1);
            }
        }
    }

    void reset() {
        lastSubmitted = lastPts = start = totalCost = cadence = 0;
        matchingGaps = count = dropped = 0;
        current = null;
    }
}
