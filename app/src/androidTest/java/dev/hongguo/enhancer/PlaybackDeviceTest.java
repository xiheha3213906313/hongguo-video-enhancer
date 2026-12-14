package dev.hongguo.enhancer;

import android.content.Context;
import android.database.Cursor;

import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.*;

/** Runs on an ordinary phone or emulator without LSPosed, Hongguo, credentials or a server. */
@RunWith(AndroidJUnit4.class)
public final class PlaybackDeviceTest {
    @Test public void settingsLaunchAndExposeOnlyPlaybackOptions() {
        try (ActivityScenario<SettingsActivity> activity = ActivityScenario.launch(SettingsActivity.class)) {
            activity.onActivity(page -> {
                try (Cursor cursor = page.getContentResolver().query(Settings.URI, null, null, null, null)) {
                    assertNotNull(cursor);
                    assertTrue(cursor.moveToFirst());
                    assertEquals(0, cursor.getColumnIndex(Settings.MODEL_KEY));
                    assertTrue(cursor.getColumnIndex("remoteProfile") >= 0);
                    assertEquals(-1, cursor.getColumnIndex("secret"));
                    assertEquals(-1, cursor.getColumnIndex("fingerprint"));
                    assertEquals(-1, cursor.getColumnIndex("host"));
                }
            });
        }
    }

    @Test public void localPipelineRendersSyntheticPixelsAndReleasesBetweenModels() throws Exception {
        Context context = ApplicationProvider.getApplicationContext();
        Settings local = Settings.DEFAULT;
        assertEquals(VideoAlgorithm.ORIGINAL, RenderCheck.runChecked(context, local.withModel(UpscaleModel.NONE)));
        assertEquals(VideoAlgorithm.FSR, RenderCheck.runChecked(context, local.withModel(UpscaleModel.FSR_1)));
        assertEquals(VideoAlgorithm.FSRCNNX, RenderCheck.runChecked(context, local.withModel(UpscaleModel.FSRCNN)));
        // A local check of a remote selection must never connect or report remote inference.
        assertEquals(VideoAlgorithm.FSR, RenderCheck.runChecked(context, local.withModel(UpscaleModel.REMOTE_DIRECT)));
    }
}
