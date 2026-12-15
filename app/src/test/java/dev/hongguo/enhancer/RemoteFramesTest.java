package dev.hongguo.enhancer;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class RemoteFramesTest {
    private static final long FIRST = 1_000_000_987L;
    private static final long STEP = 33_333_333L;
    private static final int MODE = RemoteWire.RTX_HIGH;

    private static byte[] reply(RemoteFrames.Frame input, boolean key, int model) {
        return new RemoteFrames.Frame(input.sequence(), input.ptsUs(), input.captureNs(), key, model)
                .withVideo(new byte[]{0x65});
    }

    @Test public void zeroBasedEncoderAndMicrosecondSurfaceClockStayMatched() throws Exception {
        RemoteFrames frames = new RemoteFrames();
        assertTrue(frames.submit(FIRST, 0, 30));
        assertFalse(frames.submit(FIRST + 1000, 1, 30));
        RemoteFrames.Frame first = frames.encoded(0, true);
        assertTrue(frames.submit(FIRST + STEP, 33_333, 30));
        long delta = (FIRST + STEP) / 1000 - FIRST / 1000;
        RemoteFrames.Frame second = frames.encoded(delta, false);
        RemoteFrames.Frame response = frames.receive(reply(first, true, MODE), MODE, FIRST + STEP);
        frames.decoderAccepted(response);
        assertEquals(VideoAlgorithm.REMOTE_RTX_HIGH, response.algorithm());
        frames.release(response);
        assertEquals(response, frames.take(FIRST / 1000 * 1000));
        assertNull(frames.take(FIRST));
        assertEquals(2, frames.receive(reply(second, false, MODE), MODE, FIRST + 2 * STEP).sequence());
    }

    @Test public void rejectsReplayForgedMetadataAndMissingFirstKeyframes() throws Exception {
        RemoteFrames frames = new RemoteFrames();
        assertTrue(frames.submit(FIRST, 123, 30));
        assertThrows(IOException.class, () -> frames.encoded(FIRST / 1000, false));
        RemoteFrames.Frame first = frames.encoded(FIRST / 1000, true);
        byte[] good = reply(first, true, MODE);
        byte[] forged = good.clone();
        forged[15]++;
        assertThrows(IOException.class, () -> frames.receive(forged, MODE, FIRST));
        assertThrows(IOException.class, () -> frames.receive(reply(first, false, MODE), MODE, FIRST));
        assertThrows(IOException.class, () -> frames.receive(good, RemoteWire.APPLE, FIRST));
        assertThrows(IOException.class, () -> frames.receive(good, MODE, FIRST - 1));
        assertEquals(1, frames.receive(good, MODE, FIRST).sequence());
        assertThrows(IOException.class, () -> frames.receive(good, MODE, FIRST));
    }

    @Test public void startupBackpressureIncludesNetworkAndPendingDecoderInput() throws Exception {
        RemoteFrames frames = new RemoteFrames();
        RemoteFrames.Frame[] sent = new RemoteFrames.Frame[RemoteFrames.IN_FLIGHT];
        for (int i = 0; i < sent.length; i++) {
            long capture = FIRST + i * STEP;
            assertTrue(frames.submit(capture, i, 30));
            sent[i] = frames.encoded(capture / 1000, i == 0);
        }
        long now = FIRST + sent.length * STEP;
        assertFalse(frames.submit(now, 5, 30));
        for (int i = 0; i < sent.length; i++) {
            sent[i] = frames.receive(reply(sent[i], i == 0, MODE), MODE, now);
            assertFalse(frames.submit(now, 5, 30));
        }
        frames.decoderAccepted(sent[0]);
        assertTrue(frames.submit(now, 5, 30));
        frames.decoderAccepted(sent[0]); // A duplicate completion cannot return a second slot.
        assertFalse(frames.submit(now + STEP, 6, 30));
        frames.decoderAccepted(sent[1]);
        assertTrue(frames.submit(now + STEP, 6, 30));
    }

    @Test public void acceptsDroppedFramesAndBoundsQueue() throws Exception {
        RemoteFrames frames = new RemoteFrames();
        for (int i = 0; i < RemoteFrames.IN_FLIGHT; i++) assertTrue(frames.submit(FIRST + i * STEP, i, 30));
        assertFalse(frames.submit(FIRST + RemoteFrames.IN_FLIGHT * STEP, 9, 30));
        RemoteFrames.Frame first = frames.encoded(FIRST / 1000, true);
        RemoteFrames.Frame third = frames.encoded((FIRST + 2 * STEP) / 1000, false);
        assertEquals(3, frames.receive(reply(third, true, MODE), MODE, FIRST + 3 * STEP).sequence());
        assertThrows(IOException.class, () -> frames.receive(reply(first, true, MODE), MODE, FIRST + 3 * STEP));
        assertTrue(frames.submit(FIRST + 4 * STEP, 4, 30));
    }
}
