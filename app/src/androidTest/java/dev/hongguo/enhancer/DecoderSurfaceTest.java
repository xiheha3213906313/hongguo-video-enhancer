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
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimeval;
import android.view.Surface;

import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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
    private Resolution.Size source = VIDEO;
    private Resolution.Size window;
    private final LinkedBlockingQueue<Boolean> displayed = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<VideoAlgorithm> submitted = new LinkedBlockingQueue<>();
    private final CompletableFuture<String> failure = new CompletableFuture<>();
    private final CompletableFuture<Resolution.Size> initialSize = new CompletableFuture<>();

    @Test public void decoderCanSwitchToFsrAndResumeOriginalAfterTimeout() throws Exception {
        byte[] config = Base64.getDecoder().decode(CONFIG);
        byte[][] pictures = new byte[FRAMES.length][];
        for (int i = 0; i < FRAMES.length; i++) pictures[i] = Base64.getDecoder().decode(FRAMES[i]);
        Bundle args = InstrumentationRegistry.getArguments();
        if (args.containsKey("testPort")) config = roundTrip(args, config, pictures);
        window = new Resolution.Size(source.width() * 2, source.height() * 2);
        // Act as a real TextureView consumer. An unconsumed buffer can be silently
        // replaced without a second frame-available callback.
        try (Display display = new Display(); GlPipeline reader = new GlPipeline(context().getPackageCodePath())) {
            play(display, reader, config, pictures);
        }
    }

    // Optional adb reverse fixture. It never reads or updates the user's pairing preferences.
    // Buffer all three diagnostic pictures first so slow emulators can verify correctness
    // independently of the real-time 100 ms limit used by RemoteSession.
    private byte[] roundTrip(Bundle args, byte[] config, byte[][] pictures) throws Exception {
        RemoteSpec spec = RemoteSpec.plan(VIDEO, new Resolution.Size(192, 320), nominalFrameInterval(),
                RemoteWire.PASSTHROUGH, 360, 1, 2);
        var prefs = new RemotePreferences("127.0.0.1", Integer.parseInt(args.getString("testPort")),
                args.getString("testPin"), args.getString("testSecret"), 360, 1, 2);
        var released = new CompletableFuture<Thread>();
        ParcelFileDescriptor[] pair = ParcelFileDescriptor.createSocketPair();
        try (var player = pair[1];
             var bridge = new RemoteTransportService.Bridge(pair[0], prefs,
                     ignored -> released.complete(Thread.currentThread()))) {
            Os.setsockoptTimeval(player.getFileDescriptor(), OsConstants.SOL_SOCKET,
                    OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(10_000));
            new Thread(bridge, "Test-TLS").start();
            var in = new DataInputStream(new FileInputStream(player.getFileDescriptor()));
            var out = new DataOutputStream(new FileOutputStream(player.getFileDescriptor()));
            RemoteWire.write(out, RemoteWire.START, spec.start(RemoteWire.AVC));
            assertEquals(0, expect(in, RemoteWire.READY).length);
            RemoteWire.write(out, RemoteWire.CONFIG, config);
            RemoteFrames frames = new RemoteFrames();
            long base = System.nanoTime() - 1_000_000_000L;
            for (int i = 0; i < pictures.length; i++) {
                long capture = base + i * nominalFrameInterval();
                assertTrue(frames.submit(capture, i * 33_333L, spec.fps()));
                var frame = frames.encoded(capture / 1000, i == 0);
                RemoteWire.write(out, RemoteWire.FRAME, frame.withVideo(pictures[i]));
                if (i == 0) config = expect(in, RemoteWire.CONFIG);
                byte[] response = expect(in, RemoteWire.FRAME);
                var returned = frames.receive(response, spec.model(), System.nanoTime());
                assertEquals(i + 1, returned.sequence());
                assertEquals(VideoAlgorithm.REMOTE_PASSTHROUGH, returned.algorithm());
                pictures[i] = Arrays.copyOfRange(response, RemoteWire.META_SIZE, response.length);
                frames.decoderAccepted(returned);
            }
            // Revoke a live stream just as the preferences listener or service teardown
            // would. A synchronous Conscrypt close used to crash the settings process.
            InstrumentationRegistry.getInstrumentation().runOnMainSync(bridge::close);
            assertEquals("Player pipe still open after revocation", -1, in.read());
            assertNotSame(Looper.getMainLooper().getThread(), released.get(5, TimeUnit.SECONDS));
            source = spec.output();
            return config;
        }
    }

    private static byte[] expect(DataInputStream in, int type) throws IOException {
        var packet = RemoteWire.read(in);
        if (packet.type() == RemoteWire.ERROR) throw new IOException(new String(packet.payload(), StandardCharsets.UTF_8));
        assertEquals(type, packet.type());
        return packet.payload();
    }

    private void play(Display display, GlPipeline reader, byte[] config, byte[][] pictures) throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", source.width(), source.height());
        byte[][] csd = RemoteWire.codecData(config, RemoteWire.AVC);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(csd[0]));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(csd[1]));
        SurfaceTexture sink = new SurfaceTexture(display.texture);
        sink.setDefaultBufferSize(window.width(), window.height());
        sink.setOnFrameAvailableListener(ignored -> displayed.add(true), new Handler(Looper.getMainLooper()));
        Surface original = new Surface(sink);
        EglRenderer renderer = new EglRenderer(original, Settings.DEFAULT, this,
                context().getPackageCodePath(), "decoderTest");
        MediaCodec decoder = null;
        try {
            decoder = MediaCodec.createDecoderByType("video/avc");
            decoder.configure(format, original, null, 0);
            decoder.start();
            // Hold the size until the short synchronous wait expires. The same
            // renderer must finish asynchronously, without stalling the owner.
            assertThrows(TimeoutException.class, () -> renderer.awaitInput(1));
            Handler owner = new Handler(Looper.getMainLooper());
            CompletableFuture<Surface> input = new CompletableFuture<>();
            renderer.whenInputReady(owner, 6000, (surface, error) -> {
                if (error != null) input.completeExceptionally(error);
                else if (Looper.myLooper() != owner.getLooper()) {
                    input.completeExceptionally(new AssertionError("Wrong binding thread"));
                } else input.complete(surface);
            });
            assertTrue(owner.post(() -> initialSize.complete(source)));
            Surface enhanced = input.get(8, TimeUnit.SECONDS);
            decoder.setOutputSurface(enhanced);
            renderer.accepted();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int queued = 0, shown = 0, previous = -1;
            long deadline = SystemClock.elapsedRealtime() + 30_000;
            while (shown < pictures.length && SystemClock.elapsedRealtime() < deadline) {
                if (queued <= pictures.length) {
                    int index = decoder.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        boolean eos = queued == pictures.length;
                        byte[] data = eos ? new byte[0] : pictures[queued];
                        decoder.getInputBuffer(index).put(data);
                        decoder.queueInputBuffer(index, 0, data.length, queued++ * 33_333L,
                                eos ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    }
                }
                int index = decoder.dequeueOutputBuffer(info, 20_000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    assertEquals(source, CodecMetadata.read(decoder.getOutputFormat(), false).size());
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
                    assertTrue("Decoder input abandoned before handoff", enhanced.isValid());
                    decoder.setOutputSurface(original);
                    renderer.close();
                }
            }
            assertEquals(pictures.length, shown);
            assertTrue(submitted.isEmpty());
        } finally {
            initialSize.complete(source);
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
        if (!window.equals(size)) throw new IllegalStateException("Wrong window size " + size);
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
    @Override public Resolution.Size screen() { return window; }
    @Override public Resolution.Size source() { return initialSize.join(); }
    @Override public long nominalFrameInterval() { return 33_333_333L; }
    @Override public int thermalStatus() { return 0; }
    @Override public StatusIndicator.Layout statusLayout() { return null; }
    @Override public boolean canPresent() { return true; }
    @Override public void frame(VideoAlgorithm algorithm) { submitted.add(algorithm); }
    @Override public void failed(String reason) { failure.complete(reason); }
}
