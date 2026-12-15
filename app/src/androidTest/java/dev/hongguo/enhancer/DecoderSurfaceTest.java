package dev.hongguo.enhancer;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLExt;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Surface;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static android.opengl.EGL14.*;
import static org.junit.Assert.*;

/** Exercise a running decoder, including producer handoff in both directions. */
@RunWith(AndroidJUnit4.class)
public final class DecoderSurfaceTest implements EglRenderer.Output {
    // rtx-server/selftest.py samples(Codec.AVC, 96, 160, 30), luma 40, 90, 140.
    // Extract SPS/PPS once and keep only the Annex B picture slices (types 1 and 5).
    private static final String CONFIG = "AAAAAWdCwAvaGFaEAAADAAQAAAMA8jxQqoAAAAABaM4PyA==";
    private static final String[] FRAMES = {
            "AAAAAWWIhDomKAAIx8nJycnJ1111111111111111111111114AAAAAFlD4iEOiYoAAjHycnJycnXXXXXXXXXXXXXXXXXXXXXXXXg",
            "AAAAAUGaICaicUAARVcT4nxPifE+fz+fz+fz+fz+fz+fz+fz+fz+fz+fz+fz+fz+AAAAAUEPmiAmonFAAEVXE+J8T4nxPn8/n8/n8/n8/n8/n8/n8/n8/n8/n8/n8/n8/g==",
            "AAAAAUGaQCaicUAAQVMT4nxPifE+fz+fz+fz+fz+fz+fz+fz+fz+fz+fz+fz+fz+AAAAAUEPmkAmonFAAEFTE+J8T4nxPn8/n8/n8/n8/n8/n8/n8/n8/n8/n8/n8/n8/g==",
    };
    private static final Resolution.Size VIDEO = new Resolution.Size(96, 160);
    private static final Resolution.Size WINDOW = new Resolution.Size(192, 320);
    private final LinkedBlockingQueue<Boolean> displayed = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<VideoAlgorithm> submitted = new LinkedBlockingQueue<>();
    private final CompletableFuture<String> failure = new CompletableFuture<>();

    @Test public void decoderCanSwitchToFsrAndResumeOriginalAfterTimeout() throws Exception {
        // Act as a real TextureView consumer. An unconsumed buffer can be silently
        // replaced without a second frame-available callback.
        try (Display display = new Display(); GlPipeline reader = new GlPipeline(context().getPackageCodePath())) {
            play(display, reader);
        }
    }

    private void play(Display display, GlPipeline reader) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", VIDEO.width(), VIDEO.height());
        byte[][] csd = RemoteWire.codecData(Base64.getDecoder().decode(CONFIG), RemoteWire.AVC);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd[0]));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(csd[1]));
        SurfaceTexture sink = new SurfaceTexture(display.texture);
        sink.setDefaultBufferSize(WINDOW.width(), WINDOW.height());
        sink.setOnFrameAvailableListener(ignored -> displayed.add(true), new Handler(Looper.getMainLooper()));
        Surface original = new Surface(sink);
        EglRenderer renderer = new EglRenderer(original, Settings.DEFAULT, this,
                context().getPackageCodePath(), "decoderTest");
        MediaCodec decoder = null;
        try {
            decoder = MediaCodec.createDecoderByType("video/avc");
            decoder.configure(format, original, null, 0);
            decoder.start();
            decoder.setOutputSurface(renderer.awaitInput(6000));
            renderer.accepted();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int queued = 0, shown = 0, previous = -1;
            long deadline = SystemClock.elapsedRealtime() + 30_000;
            while (shown < FRAMES.length && SystemClock.elapsedRealtime() < deadline) {
                if (queued <= FRAMES.length) {
                    int index = decoder.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        boolean eos = queued == FRAMES.length;
                        byte[] data = eos ? new byte[0] : Base64.getDecoder().decode(FRAMES[queued]);
                        decoder.getInputBuffer(index).put(data);
                        decoder.queueInputBuffer(index, 0, data.length, queued++ * 33_333L,
                                eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    }
                }
                int index = decoder.dequeueOutputBuffer(info, 20_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    assertEquals(VIDEO, CodecMetadata.read(decoder.getOutputFormat(), false).size());
                }
                if (index < 0) continue;
                assertEquals(shown * 33_333L, info.presentationTimeUs);
                decoder.releaseOutputBuffer(index, true);
                if (shown < 2) {
                    VideoAlgorithm algorithm = submitted.poll(10, TimeUnit.SECONDS);
                    assertEquals(failure.getNow("No enhanced frame"), VideoAlgorithm.FSR, algorithm);
                }
                assertEquals("No buffer for frame " + shown, Boolean.TRUE, displayed.poll(5, TimeUnit.SECONDS));
                int brightness = display.consume(sink, reader);
                assertTrue("Frozen or black frame " + shown + ": " + brightness, brightness > previous + 15);
                previous = brightness;
                shown++;
                if (shown == 1) renderer.resetPlayback();
                if (shown == 2) {
                    // Simulate the next episode stalling. Repeated visibility events must
                    // not postpone recovery, and EGL must let go before the player rebinds.
                    renderer.resetPlayback();
                    renderer.expectFirstFrame(100);
                    renderer.expectFirstFrame(60_000);
                    assertTrue(failure.get(5, TimeUnit.SECONDS).contains("首帧"));
                    decoder.setOutputSurface(original);
                }
            }
            assertEquals(FRAMES.length, shown);
            assertTrue(submitted.isEmpty());
        } finally {
            if (decoder != null) decoder.release();
            CompletableFuture<Void> stopped = new CompletableFuture<>();
            renderer.afterClose(() -> {
                original.release();
                sink.release();
                stopped.complete(null);
            });
            stopped.get(5, TimeUnit.SECONDS);
        }
    }

    @Override public void checkFirstFrame(Resolution.Size size) {
        if (!WINDOW.equals(size)) throw new IllegalStateException("Wrong window size " + size);
    }

    private static final class Display implements AutoCloseable {
        private final EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        private final EGLContext context;
        private final EGLSurface surface;
        private final int texture;

        Display() {
            assertTrue(eglInitialize(display, new int[2], 0, new int[2], 0));
            EGLConfig[] configs = new EGLConfig[1];
            assertTrue(eglChooseConfig(display, new int[]{EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                    EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
                    EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8,
                    EGL_NONE}, 0, configs, 0, 1, new int[1], 0));
            context = eglCreateContext(display, configs[0], EGL_NO_CONTEXT,
                    new int[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE}, 0);
            surface = eglCreatePbufferSurface(display, configs[0],
                    new int[]{EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE}, 0);
            assertTrue(eglMakeCurrent(display, surface, surface, context));
            texture = GlPipeline.texture(GlPipeline.EXTERNAL);
        }

        int consume(SurfaceTexture sink, GlPipeline reader) {
            sink.updateTexImage();
            float[] matrix = new float[16];
            sink.getTransformMatrix(matrix);
            reader.presentOriginal(texture, matrix, 1, 1);
            ByteBuffer pixel = ByteBuffer.allocateDirect(4);
            GLES30.glReadPixels(0, 0, 1, 1, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, pixel);
            GlPipeline.check("decoder pixel");
            return pixel.get(0) & 255;
        }

        @Override public void close() {
            GLES30.glDeleteTextures(1, new int[]{texture}, 0);
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            eglDestroySurface(display, surface);
            eglDestroyContext(display, context);
            eglTerminate(display);
            eglReleaseThread();
        }
    }

    @Override public Context context() { return ApplicationProvider.getApplicationContext(); }
    @Override public boolean canStream() { return false; }
    @Override public Resolution.Size screen() { return WINDOW; }
    @Override public Resolution.Size source() { return VIDEO; }
    @Override public long nominalFrameInterval() { return 33_333_333L; }
    @Override public int thermalStatus() { return 0; }
    @Override public StatusIndicator.Layout statusLayout() { return null; }
    @Override public boolean canPresent() { return true; }
    @Override public void frame(VideoAlgorithm algorithm) { submitted.add(algorithm); }
    @Override public void failed(String reason) { failure.complete(reason); }
}
