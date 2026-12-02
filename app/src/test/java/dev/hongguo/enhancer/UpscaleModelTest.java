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
    }

    @Test public void unknownStoredValuesUseFsr() {
        assertEquals(UpscaleModel.FSR_1, UpscaleModel.fromStoredValue(-1));
        assertEquals(UpscaleModel.FSR_1, UpscaleModel.fromStoredValue(9));
    }

    private static void assertStoredValue(int value, UpscaleModel model) {
        assertEquals(value, model.storedValue);
        assertEquals(model, UpscaleModel.fromStoredValue(value));
    }
}
