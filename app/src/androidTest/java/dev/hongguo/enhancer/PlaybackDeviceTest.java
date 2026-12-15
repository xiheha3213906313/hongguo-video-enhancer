package dev.hongguo.enhancer;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.view.Surface;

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
                    assertTrue(cursor.getColumnIndex("remotePaired") >= 0);
                    assertEquals(-1, cursor.getColumnIndex("secret"));
                    assertEquals(-1, cursor.getColumnIndex("fingerprint"));
                    assertEquals(-1, cursor.getColumnIndex("host"));
                }
            });
        }
    }

    @Test public void decoderColorMetadataRequiresExplicitSdrAndHonorsProtection() {
        MediaFormat video = MediaFormat.createVideoFormat("video/avc", 1088, 1920);
        video.setFloat(MediaFormat.KEY_FRAME_RATE, 29.97f);
        video.setInteger("crop-left", 4);
        video.setInteger("crop-right", 1083);
        video.setInteger("crop-top", 0);
        video.setInteger("crop-bottom", 1919);
        PlaybackFormat unknown = CodecMetadata.read(video, false);
        assertFalse(unknown.restricted());
        assertFalse(unknown.sdr());
        assertEquals(new Resolution.Size(1080, 1920), unknown.size());
        assertEquals(33_366_700d, unknown.interval(), 2d);
        video.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO);
        assertTrue(CodecMetadata.read(video, false).sdr());
        assertFalse(CodecMetadata.read(video, true).sdr());
        video.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback, true);
        assertTrue(CodecMetadata.read(video, false).restricted());
        video.setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback, false);
        video.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
        assertTrue(CodecMetadata.read(video, false).restricted());
        video.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG);
        assertTrue(CodecMetadata.read(video, false).restricted());
        assertTrue(CodecMetadata.read(MediaFormat.createVideoFormat("video/dolby-vision", 1920, 1080), false)
                .restricted());
    }

    @Test public void uploadEncoderAcceptsSurfaceFormatWithoutAForcedProfile() throws Exception {
        RemoteSpec spec = RemoteSpec.plan(new Resolution.Size(320, 240), new Resolution.Size(640, 480),
                33_333_333L, RemoteWire.PASSTHROUGH, 360, 1, 2);
        for (int codec : new int[]{RemoteWire.AVC, RemoteWire.HEVC}) {
            MediaFormat format = RemoteSession.uploadFormat(spec, codec);
            assertFalse(format.containsKey(MediaFormat.KEY_PROFILE));
            assertFalse(format.containsKey(MediaFormat.KEY_LEVEL));
            assertTrue(CodecMetadata.read(format, false).sdr());
        }
        // The emulator's software AVC component uses the same ACodec parameter checks
        // as OMX hardware encoders. Production playback still selects hardware only.
        MediaCodec encoder = MediaCodec.createEncoderByType("video/avc");
        Surface input = null;
        try {
            encoder.configure(RemoteSession.uploadFormat(spec, RemoteWire.AVC),
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            input = encoder.createInputSurface();
            encoder.start();
            assertTrue(input.isValid());
        } finally {
            encoder.release();
            if (input != null) input.release();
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
