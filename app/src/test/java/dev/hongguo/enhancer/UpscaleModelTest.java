package dev.hongguo.enhancer;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public final class UpscaleModelTest {
    @Test public void retainsStoredValuesFromExistingInstalls() {
        assertStoredValue(0, UpscaleModel.NONE);
        assertStoredValue(1, UpscaleModel.FSR_1);
        assertStoredValue(2, UpscaleModel.FSRCNN);
    }

    @Test public void assignsDistinctValuesToLiveActionProfiles() {
        assertStoredValue(3, UpscaleModel.LIVE_ACTION_BALANCED);
        assertStoredValue(4, UpscaleModel.LIVE_ACTION_QUALITY);
    }

    @Test public void assignsDistinctValuesToMacModels() {
        assertStoredValue(5, UpscaleModel.REMOTE_RTX);
        assertStoredValue(6, UpscaleModel.REMOTE_APPLE);
        assertStoredValue(7, UpscaleModel.REMOTE_AUTO);
        assertStoredValue(8, UpscaleModel.REMOTE_DIRECT);
        assertStoredValue(9, UpscaleModel.REMOTE_RTX_MEDIUM);
        assertStoredValue(10, UpscaleModel.REMOTE_RTX_HIGH);
        assertStoredValue(11, UpscaleModel.REMOTE_RTX_ULTRA);
    }

    @Test public void unknownStoredValuesUseFsr() {
        assertEquals(UpscaleModel.FSR_1, UpscaleModel.fromStoredValue(-1));
        assertEquals(UpscaleModel.FSR_1, UpscaleModel.fromStoredValue(12));
    }

    @Test public void reportedRtxTierMatchesTheActualReturnedFrame() {
        assertRtxMode(UpscaleModel.REMOTE_RTX_MEDIUM, 5, VideoAlgorithm.REMOTE_RTX_MEDIUM);
        assertRtxMode(UpscaleModel.REMOTE_RTX_HIGH, 6, VideoAlgorithm.REMOTE_RTX_HIGH);
        assertRtxMode(UpscaleModel.REMOTE_RTX_ULTRA, 7, VideoAlgorithm.REMOTE_RTX_ULTRA);
    }

    private static void assertRtxMode(UpscaleModel selection, int wireId, VideoAlgorithm reported) {
        assertEquals(wireId, selection.remoteModel());
        assertEquals(reported, VideoAlgorithm.forRemoteModel(wireId));
    }

    private static void assertStoredValue(int value, UpscaleModel model) {
        assertEquals(value, model.storedValue);
        assertEquals(model, UpscaleModel.fromStoredValue(value));
    }
}
