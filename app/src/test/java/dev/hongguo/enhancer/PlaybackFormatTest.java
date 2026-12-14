package dev.hongguo.enhancer;

import org.junit.Test;
import static org.junit.Assert.*;

public final class PlaybackFormatTest {
    @Test public void usesInclusiveCropAndHandlesFloatingPointRates() {
        PlaybackFormat format = PlaybackFormat.of(1088, 1920, 4, 0, 1083, 1919, 29.97, false, true);
        assertEquals(new Resolution.Size(1080, 1920), format.size());
        assertEquals(33_366_700L, format.interval());
        assertTrue(format.sdr());
    }

    @Test public void ignoresBrokenCropAndMissingMetadata() {
        PlaybackFormat format = PlaybackFormat.of(720, 1280, 2, 0, 720, 1279, Double.NaN, false, false);
        assertEquals(new Resolution.Size(720, 1280), format.size());
        assertEquals(0, format.interval());
        assertFalse(format.sdr());
        assertNull(PlaybackFormat.of(0, 0, -1, -1, -1, -1, 60, false, true).size());
    }

    @Test public void anOutputFormatCannotUndoAProtectionDecision() {
        PlaybackFormat safe = PlaybackFormat.of(640, 480, -1, -1, -1, -1, 24, false, true);
        PlaybackFormat restricted = PlaybackFormat.of(0, 0, -1, -1, -1, -1, 0, true, true);
        PlaybackFormat changed = safe.updated(restricted).updated(safe);
        assertTrue(changed.restricted());
        assertFalse(changed.sdr());
        assertEquals(safe.size(), changed.size());
        assertEquals(safe.interval(), changed.interval());
    }
}
