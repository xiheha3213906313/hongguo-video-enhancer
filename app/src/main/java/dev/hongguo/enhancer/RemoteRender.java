package dev.hongguo.enhancer;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLExt;
import android.os.Handler;
import android.view.Surface;

import static android.opengl.EGL14.*;
import static android.opengl.GLES30.glDeleteTextures;

final class RemoteRender implements AutoCloseable {
    static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final long WAIT_NS = RemoteSession.MAX_FRAME_AGE_NS;
    private static final long RETRY_NS = 2_000_000_000L;
    private static final long CONNECT_TIMEOUT_NS = 12_000_000_000L;
    private static final long FRAME_TIMEOUT_NS = 1_500_000_000L;

    record Decision(VideoAlgorithm algorithm, Resolution.Size size, long ptsUs, boolean waiting) {
        static final Decision LOCAL = new Decision(null, null, 0, false);
        static final Decision WAIT = new Decision(null, null, 0, true);
    }

    private final Context app;
    private final Handler handler;
    private final Runnable redraw;
    private final Runnable deadline;
    private final float[] transform = new float[16];
    private RemoteSession session;
    private EGLSurface uploadSurface = EGL_NO_SURFACE;
    private EGLDisplay display = EGL_NO_DISPLAY;
    private SurfaceTexture returnedTexture;
    private Surface returnedSurface;
    private int returnedOes;
    private boolean pendingTexture;
    private boolean avcOnly;
    private int maximumProfile = 720;
    private long retryAt;
    private long attemptAt;
    private long lastLocal;
    private long lastPresented;
    private long waitUntil;
    private long lastHandover;
    private long lastFrameAt;
    private long streamingSince;
    private long lastLog;
    private long streamId;

    RemoteRender(Context app, Handler handler, Runnable redraw) {
        this.app = app;
        this.handler = handler;
        this.redraw = redraw;
        this.deadline = redraw;
    }

    Decision draw(Settings settings, Resolution.Size source, Resolution.Size output, long nominalInterval,
            EGLDisplay display, EGLConfig config, EGLContext context, EGLSurface screen,
            GlPipeline pipeline, int sourceOes, float[] sourceMatrix, long captured, long mediaPtsUs,
            boolean fresh) {
        this.display = display;
        long now = System.nanoTime();
        lastLocal = fresh ? captured : lastLocal;
        if (session != null && session.failure() != null) {
            failed(now, session.failure(), true);
        }
        if (session != null && !session.connected() && now - attemptAt > CONNECT_TIMEOUT_NS) {
            failed(now, "Mac 连接或模型预热超时", false);
        }
        if (session != null && streamingSince > 0
                && now - Math.max(streamingSince, lastFrameAt) > FRAME_TIMEOUT_NS) {
            failed(now, "未收到满足低缓冲时限的 Mac 画面", false);
        }
        RemoteSession.Spec spec = spec(settings, source, output, nominalInterval);
        if (session != null && !session.spec().equals(spec)) reset();
        if (spec == null || now < retryAt) return showLocal();
        try {
            if (session == null) {
                if (!fresh) return showLocal();
                int[] recordable = new int[1];
                if (!eglGetConfigAttrib(display, config, EGL_RECORDABLE_ANDROID, recordable, 0)
                        || recordable[0] != EGL_TRUE) {
                    eglGetError();
                    failed(now, "当前 EGL 输出不支持录制缓冲区", false);
                    return showLocal();
                }
                attemptAt = now;
                session = begin(spec);
            }
            Surface encoder = session.inputSurface();
            if (encoder != null && fresh) {
                if (streamingSince == 0) streamingSince = now;
                if (session.enqueueInput(captured, mediaPtsUs)) {
                    upload(display, config, context, screen, pipeline, sourceOes, sourceMatrix, source, encoder,
                            spec.input(), captured);
                }
            }
            RemoteSession.Frame frame = null;
            if (pendingTexture) {
                pendingTexture = false;
                returnedTexture.updateTexImage();
                frame = session.takeFrame(returnedTexture.getTimestamp());
            }
            now = System.nanoTime();
            if (frame != null && now - frame.captureNs() <= WAIT_NS) {
                lastFrameAt = now;
                if (frame.captureNs() > lastPresented) {
                    returnedTexture.getTransformMatrix(transform);
                    pipeline.presentDecoded(returnedOes, transform, spec.output(), output);
                    lastPresented = frame.captureNs();
                    deferLocalUntil(now + WAIT_NS);
                    if (now - lastLog >= 5_000_000_000L) {
                        lastLog = now;
                        Diagnostics.info("Mac " + frame.algorithm().label + " " + spec.input() + " → " + spec.output()
                                + " codec=" + (session.usingHevc() ? "HEVC" : "H.264")
                                + " captureToRenderMs=" + ((now - frame.captureNs()) / 1_000_000));
                    }
                    return new Decision(frame.algorithm(), spec.output(), frame.ptsUs(), false);
                }
                if (now >= waitUntil && now - lastHandover >= RETRY_NS) {
                    lastHandover = now;
                    deferLocalUntil(now + WAIT_NS);
                }
            }
            return now < waitUntil ? Decision.WAIT : showLocal();
        } catch (RuntimeException failure) {
            Diagnostics.warning("Mac 视频输出不可用", failure);
            failed(now, "Mac 视频输出不可用", true);
            return showLocal();
        }
    }

    private Decision showLocal() {
        lastPresented = Math.max(lastLocal, lastPresented);
        return Decision.LOCAL;
    }

    private void deferLocalUntil(long until) {
        waitUntil = until;
        handler.removeCallbacks(deadline);
        handler.postDelayed(deadline, Math.max(1, (until - System.nanoTime() + 999_999) / 1_000_000));
    }

    private RemoteSession begin(RemoteSession.Spec spec) {
        long id = ++streamId;
        returnedOes = GlPipeline.texture(GlPipeline.EXTERNAL);
        returnedTexture = new SurfaceTexture(returnedOes);
        returnedTexture.setDefaultBufferSize(spec.output().width(), spec.output().height());
        returnedTexture.setOnFrameAvailableListener(texture -> {
            if (id != streamId) return;
            pendingTexture = true;
            redraw.run();
        }, handler);
        returnedSurface = new Surface(returnedTexture);
        RemoteSession result = new RemoteSession(app, spec, returnedSurface, avcOnly,
                () -> handler.post(() -> { if (id == streamId) redraw.run(); }));
        result.start();
        return result;
    }

    private void upload(EGLDisplay display, EGLConfig config, EGLContext context, EGLSurface screen,
            GlPipeline pipeline, int oes, float[] matrix, Resolution.Size source, Surface encoder,
            Resolution.Size input, long captured) {
        if (uploadSurface == EGL_NO_SURFACE) {
            uploadSurface = eglCreateWindowSurface(display, config, encoder, new int[]{EGL_NONE}, 0);
        }
        if (uploadSurface == EGL_NO_SURFACE || !eglMakeCurrent(display, uploadSurface, uploadSurface, context)) {
            throw new IllegalStateException("EGL 上传 Surface 0x" + Integer.toHexString(eglGetError()));
        }
        try {
            pipeline.presentDecoded(oes, matrix, source, input);
            EGLExt.eglPresentationTimeANDROID(display, uploadSurface, captured);
            if (!eglSwapBuffers(display, uploadSurface)) {
                throw new IllegalStateException("EGL 上传失败 0x" + Integer.toHexString(eglGetError()));
            }
        } finally {
            if (!eglMakeCurrent(display, screen, screen, context)) {
                throw new IllegalStateException("EGL 显示恢复失败 0x" + Integer.toHexString(eglGetError()));
            }
        }
    }

    private RemoteSession.Spec spec(Settings settings, Resolution.Size source, Resolution.Size target, long interval) {
        int profile = Math.min(settings.remote().profile(), maximumProfile);
        if (profile < 128 || source.shortEdge() < 2 || target.shortEdge() < 2) return null;
        Resolution.Size input = even(Resolution.scale(source, Math.min(1, (double) profile / source.shortEdge())));
        double limit = Math.min(1, 2d * profile / target.shortEdge());
        limit = Math.min(limit, 4096d / Math.max(target.width(), target.height()));
        Resolution.Size output = even(Resolution.scale(target, limit));
        int fps = interval <= 0 ? 30 : Math.max(10, Math.min(30, (int) Math.round(1_000_000_000d / interval)));
        int model = switch (settings.model()) {
            case REMOTE_RTX -> RemoteWire.RTX;
            case REMOTE_APPLE -> RemoteWire.APPLE;
            case REMOTE_DIRECT -> RemoteWire.PASSTHROUGH;
            default -> RemoteWire.AUTOMATIC;
        };
        int upload = settings.remote().upload() > 0 ? settings.remote().upload() : profile <= 360 ? 8 : profile <= 540 ? 12 : 15;
        int download = settings.remote().download() > 0 ? settings.remote().download() : profile <= 360 ? 15 : profile <= 540 ? 24 : 30;
        return new RemoteSession.Spec(input, output, fps, model, upload, download);
    }

    private static Resolution.Size even(Resolution.Size size) {
        return new Resolution.Size(Math.max(2, size.width() & ~1), Math.max(2, size.height() & ~1));
    }

    private void failed(long now, String reason, boolean tryAvc) {
        Diagnostics.info("回退手机超分 · " + reason);
        if (tryAvc && session != null && session.usingHevc()) {
            avcOnly = true;
        } else if (session != null) {
            int shortEdge = session.spec().input().shortEdge();
            if (shortEdge > 360) maximumProfile = shortEdge > 540 ? 540 : 360;
        }
        reset();
        retryAt = now + RETRY_NS;
    }

    void reset() {
        ++streamId;
        handler.removeCallbacks(deadline);
        if (uploadSurface != EGL_NO_SURFACE) eglDestroySurface(display, uploadSurface);
        uploadSurface = EGL_NO_SURFACE;
        if (session != null) session.close();
        session = null;
        if (returnedSurface != null) returnedSurface.release();
        if (returnedTexture != null) returnedTexture.release();
        if (returnedOes != 0) glDeleteTextures(1, new int[]{returnedOes}, 0);
        returnedSurface = null;
        returnedTexture = null;
        returnedOes = 0;
        pendingTexture = false;
        streamingSince = lastFrameAt = waitUntil = lastPresented = lastLocal = 0;
    }

    @Override public void close() { reset(); }
}
