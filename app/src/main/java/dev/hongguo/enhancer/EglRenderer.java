package dev.hongguo.enhancer;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.hardware.DataSpace;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.EGLExt;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Surface;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;

import static android.opengl.EGL14.*;
import static android.opengl.GLES30.*;

final class EglRenderer {
    private static final int EGL_CONTEXT_MINOR_VERSION_KHR = 0x30FB;
    private static final long WINDOW_RETRY_INTERVAL_MS = 50;
    private static final long WINDOW_RETRY_TIMEOUT_MS = 250;

    interface Output {
        Context context();
        boolean canStream();
        Resolution.Size screen();
        default Resolution.Size viewport() { return null; }
        Resolution.Size source();
        long nominalFrameInterval();
        int thermalStatus();
        StatusIndicator.Layout statusLayout();
        boolean canPresent();
        default void checkFirstFrame(Resolution.Size size) {}
        void frame(VideoAlgorithm algorithm);
        void failed(String reason);
    }

    private final HandlerThread thread = new HandlerThread("HongguoSR-EGL");
    private final Handler handler;
    private final Surface destination;
    private Settings settings;
    private volatile Settings requestedSettings;
    private final Output output;
    private final String apkPath;
    private final String session;
    private final float[] matrix = new float[16];
    private final int[] dimension = new int[1];
    private final CompletableFuture<Surface> prepared = new CompletableFuture<>();
    private final CompletableFuture<Void> outputDetached = new CompletableFuture<>();
    private final CompletableFuture<Void> stopped = new CompletableFuture<>();
    private EGLDisplay display = EGL_NO_DISPLAY;
    private EGLContext context = EGL_NO_CONTEXT;
    private EGLSurface bootstrap = EGL_NO_SURFACE;
    private EGLSurface window = EGL_NO_SURFACE;
    private EGLConfig eglConfig;
    private boolean initialized;
    private boolean resizeAvailable = true;
    private boolean bufferSizeChanged;
    private GlPipeline pipeline;
    private RemoteRender remote;
    private SurfaceTexture decoderTexture;
    private Surface decoderSurface;
    private int oes;
    private volatile boolean closed;
    private boolean retiring;
    private boolean pending;
    private boolean started;
    private boolean firstFrame;
    private long firstFrameDeadline;
    private UpscaleModel renderingModel;
    private String fallback;
    private boolean lightFsr;
    private Resolution.Plan plan;
    private Resolution.Size screenUsed;
    private Resolution.Size requestedWindow;
    private long retryWindowAt;
    private long retryWindowUntil;
    private Resolution.Size reportedWindow;
    private List<Resolution.Size> reportedStages = List.of();
    private Resolution.Size surfaceLimit;
    private boolean sourceEstimated;
    private final Set<String> modelProblems = new LinkedHashSet<>();
    private long lastTextureTimestamp;
    private long interval = 33_333_333L;
    private long windowStart;
    private long windowCost;
    private int windowFrames;
    private int overloadedWindows;
    private final FrameMetrics metrics = new FrameMetrics();
    private FrameMetrics.Sample sample;
    private long lastSubmitNs;
    private long statusAt;
    private long loggedAt;
    private long totalFrames;
    private VideoAlgorithm algorithm;
    private StatusIndicator.Layout presentedStatusLayout;
    private boolean optionsDirty;
    private final Runnable applySettings = this::applyRequestedSettings;
    private final Runnable redrawForScreen = () -> {
        if (!destinationIsValid()) return;
        if (pending) drawFrameIfPending();
        else if (plan != null) drawFrame(false);
    };
    private final Runnable retryWindow = () -> {
        if (plan == null || !destinationIsValid()) return;
        optionsDirty = true;
        drawFrame(false);
    };
    private final Runnable checkFirstFrame = () -> {
        if (!firstFrame && !closed) fail("播放器启动后，模块未能提交首帧", null);
    };

    EglRenderer(Surface destination, Settings settings, Output output, String apkPath, String session) {
        this.destination = destination;
        this.settings = settings;
        requestedSettings = settings;
        this.output = output;
        this.apkPath = apkPath;
        this.session = session;
        renderingModel = settings.model();
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(this::prepare);
    }

    Surface awaitInput(int timeoutMs) throws Exception {
        return prepared.get(timeoutMs, TimeUnit.MILLISECONDS);
    }

    // EGL can take longer than a player setter may safely wait. Keep its original
    // surface connected until the owner can switch to a fully prepared input.
    void whenInputReady(Handler owner, int timeoutMs, BiConsumer<Surface, Throwable> callback) {
        Runnable timeout = () -> prepared.completeExceptionally(new TimeoutException("EGL input not ready"));
        if (!owner.postDelayed(timeout, timeoutMs)) {
            close();
            return;
        }
        prepared.whenComplete((input, error) -> {
            owner.removeCallbacks(timeout);
            if (!closed && !owner.post(() -> {
                if (!closed) callback.accept(input, error);
            })) close();
        });
    }

    private void prepare() {
        if (closed) return;
        try {
            display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
            require(display != EGL_NO_DISPLAY && eglInitialize(display, new int[2], 0, new int[2], 0),
                    "eglInitialize");
            initialized = true;
            int[] attributes = {EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
                    EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL_RED_SIZE, 8,
                    EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 0, EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            require(eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) && count[0] > 0,
                    "eglChooseConfig");
            eglConfig = configs[0];
            int[] recordable = java.util.Arrays.copyOf(attributes, attributes.length + 2);
            recordable[attributes.length - 1] = RemoteRender.EGL_RECORDABLE_ANDROID;
            recordable[attributes.length] = EGL_TRUE;
            recordable[attributes.length + 1] = EGL_NONE;
            if (eglChooseConfig(display, recordable, 0, configs, 0, 1, count, 0) && count[0] > 0) {
                eglConfig = configs[0];
            } else {
                eglGetError();
            }
            bootstrap = eglCreatePbufferSurface(display, eglConfig,
                    new int[]{EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE}, 0);
            require(bootstrap != EGL_NO_SURFACE, "eglCreatePbufferSurface");
            context = eglCreateContext(display, eglConfig, EGL_NO_CONTEXT,
                    new int[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_CONTEXT_MINOR_VERSION_KHR, 1, EGL_NONE}, 0);
            if (context == EGL_NO_CONTEXT) {
                eglGetError();
            } else if (!eglMakeCurrent(display, bootstrap, bootstrap, context)) {
                eglGetError();
                require(eglDestroyContext(display, context), "eglDestroyContext");
                context = EGL_NO_CONTEXT;
            }
            if (context == EGL_NO_CONTEXT) {
                context = eglCreateContext(display, eglConfig, EGL_NO_CONTEXT,
                        new int[]{EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE}, 0);
                require(context != EGL_NO_CONTEXT, "eglCreateContext");
                require(eglMakeCurrent(display, bootstrap, bootstrap, context), "eglMakeCurrent(pbuffer)");
            }
            oes = GlPipeline.texture(GlPipeline.EXTERNAL);
            decoderTexture = new SurfaceTexture(oes);
            Resolution.Size size = Resolution.frameSize(output.source(), output.viewport(), output.screen(), false);
            if (size != null) decoderTexture.setDefaultBufferSize(size.width(), size.height());
            decoderTexture.setOnFrameAvailableListener(texture -> drawFrame(true), handler);
            decoderSurface = new Surface(decoderTexture);
            prepared.complete(decoderSurface);
        } catch (RuntimeException | LinkageError failure) {
            prepared.completeExceptionally(failure);
        }
    }

    void accepted() {
        handler.post(() -> {
            if (closed) return;
            started = true;
            drawFrameIfPending();
        });
    }

    void settingsChanged(Settings next) {
        requestedSettings = next;
        handler.removeCallbacks(applySettings);
        handler.post(applySettings);
    }

    private void applyRequestedSettings() {
        if (closed) return;
        Settings next = requestedSettings;
        boolean modelChanged = next.model() != settings.model();
        boolean geometryChanged = next.input() != settings.input() || next.output() != settings.output();
        boolean fallbackChanged = next.fsrcnnFallback() != settings.fsrcnnFallback();
        boolean styleChanged = next.detailed() != settings.detailed();
        if (pipeline != null && modelChanged && (settings.model().isLiveAction() || next.model().isLiveAction())) {
            pipeline.resetTextures();
        }
        boolean remoteChanged = !next.remote().equals(settings.remote());
        settings = next;
        if (remoteChanged || modelChanged || geometryChanged) stopRemote();
        if (modelChanged || geometryChanged || fallbackChanged || remoteChanged) {
            resetRenderingModel();
            resetMetrics();
        } else if (!styleChanged) {
            return;
        }
        optionsDirty = true;
        if (plan != null && destinationIsValid()) drawFrame(false);
    }

    void resetPerformance() {
        handler.post(this::resetMetrics);
    }

    void resetPlayback() {
        handler.post(() -> {
            if (closed) return;
            clearFirstFrameDeadline();
            handler.removeCallbacks(retryWindow);
            retryWindowAt = retryWindowUntil = 0;
            firstFrame = false;
            lastTextureTimestamp = 0;
            stopRemote();
            plan = null;
            resetRenderingModel();
            resetMetrics();
        });
    }

    void resetRemote() { handler.post(this::stopRemote); }

    private void stopRemote() {
        if (remote != null) remote.close();
        remote = null;
    }

    private void redrawForRemote() {
        if (closed || plan == null || !output.canPresent()) return;
        optionsDirty = true;
        drawFrame(false);
    }

    private void resetRenderingModel() {
        renderingModel = settings.model();
        lightFsr = false;
        fallback = null;
        modelProblems.clear();
        sourceEstimated = false;
        surfaceLimit = null;
    }

    private void resetMetrics() {
        metrics.reset();
        sample = null;
        statusAt = loggedAt = lastSubmitNs = windowStart = windowCost = 0;
        windowFrames = overloadedWindows = 0;
        interval = 33_333_333L;
    }

    private void drawFrameIfPending() {
        if (pending) drawFrame(true);
    }

    void expectFirstFrame(int timeoutMillis) {
        handler.post(() -> {
            if (closed || firstFrame) return;
            // Repeated visibility callbacks must not keep pushing the deadline into the future.
            long deadline = SystemClock.uptimeMillis() + timeoutMillis;
            if (firstFrameDeadline != 0 && deadline >= firstFrameDeadline) return;
            handler.removeCallbacks(checkFirstFrame);
            firstFrameDeadline = deadline;
            handler.postAtTime(checkFirstFrame, deadline);
        });
    }

    void cancelFirstFrameWatchdog() {
        handler.post(this::clearFirstFrameDeadline);
    }

    private void clearFirstFrameDeadline() {
        handler.removeCallbacks(checkFirstFrame);
        firstFrameDeadline = 0;
    }

    void sourceChanged(Resolution.Size size) {
        handler.post(() -> {
            if (!closed && decoderTexture != null) decoderTexture.setDefaultBufferSize(size.width(), size.height());
        });
    }

    void screenChanged() {
        if (closed) return;
        handler.removeCallbacks(redrawForScreen);
        handler.post(redrawForScreen);
    }

    private boolean destinationIsValid() {
        return !closed && destination.isValid();
    }

    private void drawFrame(boolean freshFrame) {
        if (closed || retiring) return;
        if (!started) {
            pending = true;
            return;
        }
        try {
            // A retained SurfaceTexture can be between two views. Do not render
            // or upload until an eligible host takes ownership again.
            if (!output.canPresent()) {
                if (!destinationIsValid()) {
                    fail("播放输出已失效", null);
                    return;
                }
                if (freshFrame) pending = true;
                stopRemote();
                return;
            }
            if (freshFrame) pending = false;
            long began = System.nanoTime();
            Resolution.Size screen = output.screen();
            Resolution.Size previousScreen = screenUsed;
            boolean changedScreen = screen != null && !screen.equals(previousScreen);
            StatusIndicator.Layout statusLayout = output.statusLayout();
            boolean changedStatusLayout = !Objects.equals(statusLayout, presentedStatusLayout);
            long timestamp = lastTextureTimestamp;
            Resolution.Size source;
            if (freshFrame) {
                decoderTexture.updateTexImage();
                timestamp = decoderTexture.getTimestamp();
                if (timestamp > 0 && timestamp == lastTextureTimestamp) {
                    if (changedScreen || changedStatusLayout || optionsDirty) drawFrame(false);
                    return;
                }
                if (isHdr(decoderTexture)) {
                    fail("HDR 画面", null);
                    return;
                }
                decoderTexture.getTransformMatrix(matrix);
                Resolution.Size decoded = output.source();
                if (decoded == null && !sourceEstimated) {
                    Diagnostics.info(session + " no video dimensions yet, using the display size locally");
                }
                sourceEstimated = decoded == null;
                source = Resolution.frameSize(decoded, output.viewport(), screen, Math.abs(matrix[1]) > Math.abs(matrix[0]));
            } else {
                if (!changedScreen && !optionsDirty) {
                    if (!changedStatusLayout) return;
                    if (lastSubmitNs != 0 && began - lastSubmitNs < 100_000_000L) {
                        // A playing video will use the new placement on its next frame.
                        handler.removeCallbacks(redrawForScreen);
                        handler.postDelayed(redrawForScreen, 100);
                        return;
                    }
                }
                if (plan == null) return;
                source = plan.source();
            }
            if (screen == null || source == null) return;
            Resolution.Plan next = Resolution.plan(source, settings.input(), settings.output(), screen);
            boolean geometryChanged = !next.equals(plan) || changedScreen;
            boolean changedPlan = geometryChanged || optionsDirty;
            optionsDirty = false;
            if (geometryChanged) {
                stopRemote();
                surfaceLimit = null;
                modelProblems.clear();
            }
            if (pipeline != null && !next.equals(plan)) pipeline.resetTextures();
            plan = next;
            screenUsed = screen;
            if (freshFrame && lastSubmitNs > 0 && began - lastSubmitNs >= FrameMetrics.IDLE_NS) resetMetrics();
            if (freshFrame && lastSubmitNs > 0 && lastTextureTimestamp > 0 && timestamp > lastTextureTimestamp) {
                long gap = timestamp - lastTextureTimestamp;
                if (gap >= 8_000_000 && gap <= 100_000_000) interval = (interval * 7 + gap) / 8;
            }
            lastTextureTimestamp = timestamp;
            Resolution.Size target = plan.output();
            if (renderingModel == UpscaleModel.FSRCNN && settings.fsrcnnFallback() == Settings.KEEP_MODEL) {
                if (surfaceLimit != null) target = surfaceLimit;
                else if (Resolution.modelScale(plan.input(), target) > Resolution.MAX_MODEL_SCALE) {
                    handleModelProblem("所需超分倍率超过 4×，按原生 4× 尺寸输出", null, false);
                    target = Resolution.limitToModel(plan.input(), target);
                }
            }
            if (!ensureWindow(target, changedScreen)) return;
            Resolution.Size actualWindow = actualWindow();
            int scale = Resolution.modelScale(plan.input(), actualWindow);
            boolean liveActionUpscale = renderingModel.isLiveAction() && Resolution.needsUpscale(source, actualWindow);
            if ((renderingModel == UpscaleModel.FSRCNN && scale > 1 || liveActionUpscale)
                    && output.thermalStatus() >= PowerManager.THERMAL_STATUS_SEVERE
                    && !handleModelProblem("设备温度过高", null, false)) return;
            if (renderingModel == UpscaleModel.FSRCNN && scale > Resolution.MAX_MODEL_SCALE) {
                if (settings.fsrcnnFallback() == Settings.KEEP_MODEL) {
                    surfaceLimit = Resolution.limitToModel(plan.input(), actualWindow);
                    if (!ensureWindow(surfaceLimit, false)) return;
                    actualWindow = actualWindow();
                    scale = Resolution.modelScale(plan.input(), actualWindow);
                    if (scale > Resolution.MAX_MODEL_SCALE) {
                        handleModelProblem("输出窗口无法限制到模型尺寸", null, true);
                        return;
                    }
                    handleModelProblem("所需超分倍率超过 4×，按原生 4× 尺寸输出", null, false);
                } else if (!handleModelProblem("所需超分倍率超过 4×", null, false)) return;
            }
            VideoAlgorithm executed;
            List<Resolution.Size> stages;
            RemoteRender.Decision returned = RemoteRender.Decision.LOCAL;
            if (renderingModel.isRemote() && settings.remote().paired() && !sourceEstimated && output.canStream()) {
                if (remote == null) remote = new RemoteRender(output.context(), handler, this::redrawForRemote);
                returned = remote.draw(settings, source, actualWindow, output.nominalFrameInterval(),
                        display, eglConfig, context, window, pipeline, oes, matrix, began, timestamp / 1000, freshFrame);
                if (returned.waiting()) return;
            } else {
                stopRemote();
            }
            if (returned.algorithm() != null) {
                executed = returned.algorithm();
                stages = List.of(returned.size());
            } else if (renderingModel == UpscaleModel.NONE) {
                pipeline.presentOriginal(oes, matrix, actualWindow.width(), actualWindow.height());
                executed = VideoAlgorithm.ORIGINAL;
                stages = List.of();
            } else if (settings.model().isLiveAction() && !Resolution.needsUpscale(source, actualWindow)) {
                pipeline.presentDecoded(oes, matrix, source, actualWindow);
                executed = source.equals(actualWindow) ? VideoAlgorithm.IDENTITY : VideoAlgorithm.RESIZE;
                stages = List.of();
            } else {
                GlPipeline.Result result = switch (renderingModel) {
                    case FSRCNN -> renderFsrcnn(actualWindow, scale);
                    case LIVE_ACTION_BALANCED, LIVE_ACTION_QUALITY -> renderLiveAction(actualWindow);
                    default -> renderFsr(actualWindow);
                };
                if (result == null) return;
                stages = new ArrayList<>(result.stages().size() + 1);
                stages.add(plan.input());
                stages.addAll(result.stages());
                executed = result.algorithm();
                if (renderingModel.isRemote() && (executed == VideoAlgorithm.FSR || executed == VideoAlgorithm.EASU)) {
                    executed = VideoAlgorithm.REMOTE_FALLBACK;
                }
                if (executed == VideoAlgorithm.IDENTITY && (!plan.source().equals(plan.input())
                        || !plan.input().equals(actualWindow))) executed = VideoAlgorithm.RESIZE;
            }
            boolean changedWindow = !actualWindow.equals(reportedWindow);
            boolean changedStages = !stages.equals(reportedStages);
            boolean changedAlgorithm = executed != algorithm;
            boolean newMetrics = changedWindow || changedStages || changedAlgorithm || geometryChanged;
            // Draw the label into the same back buffer that holds this algorithm's result.
            pipeline.presentStatus(executed, plan.source(), stages, actualWindow,
                    newMetrics ? null : sample, statusLayout, settings.detailed());

            if (!destinationIsValid()) {
                fail("播放输出已换绑", null);
                return;
            }
            if (!output.canPresent()) {
                optionsDirty = true;
                stopRemote();
                return;
            }
            if (!firstFrame) output.checkFirstFrame(actualWindow);
            long presentation = System.nanoTime();
            // Decoder timestamps can be media PTS or nanoseconds on the monotonic clock.
            if (freshFrame && timestamp > presentation && timestamp - presentation < 20_000_000L) {
                presentation = timestamp;
            }
            EGLExt.eglPresentationTimeANDROID(display, window, presentation);
            require(eglSwapBuffers(display, window), "eglSwapBuffers");
            presentedStatusLayout = statusLayout;
            if (changedWindow) {
                reportedWindow = actualWindow;
                Diagnostics.info(session + " window=" + actualWindow + " requested=" + requestedWindow);
            }
            if (changedStages) reportedStages = List.copyOf(stages);
            if (newMetrics && algorithm != null) resetMetrics();
            algorithm = executed;
            if (changedAlgorithm || changedPlan || changedWindow || changedStages) logPlan();
            if (!firstFrame) {
                firstFrame = true;
                clearFirstFrameDeadline();
                Diagnostics.info(session + " firstFrame output=" + plan.output() + " window=" + actualWindow);
            }
            if (changedScreen && previousScreen != null) {
                Diagnostics.info(session + " screenChanged " + previousScreen + " -> " + screen
                        + " output=" + plan.output() + " window=" + actualWindow);
            }
            long finished = System.nanoTime();
            if (freshFrame || returned.algorithm() != null) report(finished,
                    returned.algorithm() == null ? timestamp : returned.ptsUs() * 1000, finished - began,
                    changedAlgorithm || changedPlan || changedWindow || changedStages);
            else showStatus();
        } catch (RuntimeException | IOException | LinkageError failure) {
            fail("视频渲染失败", failure);
        }
    }

    private Resolution.Size actualWindow() {
        return new Resolution.Size(windowSize(EGL_WIDTH), windowSize(EGL_HEIGHT));
    }

    private GlPipeline.Result renderFsrcnn(Resolution.Size actualWindow, int scale) {
        try {
            GlPipeline.Result result = pipeline.renderFsrcnn(pipeline.fromDecoder(oes, matrix, plan), scale);
            pipeline.present(result.texture(), actualWindow.width(), actualWindow.height());
            if (scale > 1) {
                glFinish();
                GlPipeline.check("finishing FSRCNN frame");
            }
            return result;
        } catch (RuntimeException | IOException failure) {
            clearFailedModelFrame();
            if (!handleModelProblem("FSRCNN " + scale + "× 渲染不可用", failure, true)) return null;
            return renderFsr(actualWindow);
        }
    }

    private GlPipeline.Result renderLiveAction(Resolution.Size actualWindow) {
        try {
            GlPipeline.Result result = pipeline.renderLiveAction(pipeline.fromDecoder(oes, matrix, plan),
                    renderingModel, actualWindow);
            pipeline.present(result.texture(), actualWindow.width(), actualWindow.height());
            return result;
        } catch (RuntimeException | IOException | LinkageError failure) {
            clearFailedModelFrame();
            if (!handleModelProblem(renderingModel.label + " 渲染不可用", failure, true)) return null;
            return renderFsr(actualWindow);
        }
    }

    private void clearFailedModelFrame() {
        for (int i = 0; i < 8 && glGetError() != GL_NO_ERROR; i++) {
            // Drain model errors before reusing this context for FSR.
        }
        pipeline.resetTextures();
    }

    private GlPipeline.Result renderFsr(Resolution.Size actualWindow) {
        GlPipeline.Result result = pipeline.renderFsr(pipeline.fromDecoder(oes, matrix, plan),
                plan.output(), lightFsr);
        pipeline.present(result.texture(), actualWindow.width(), actualWindow.height());
        return result;
    }

    private boolean ensureWindow(Resolution.Size size, boolean changedScreen) throws IOException {
        if (window != EGL_NO_SURFACE && size.equals(requestedWindow) && (!changedScreen
                || (windowSize(EGL_WIDTH) == size.width() && windowSize(EGL_HEIGHT) == size.height()))) {
            return true;
        }
        if (SystemClock.uptimeMillis() < retryWindowAt) return false;
        // Without the optional JNI bridge, render at the native window size.
        if (!resizeAvailable && window != EGL_NO_SURFACE) {
            requestedWindow = size;
            return true;
        }
        if (window != EGL_NO_SURFACE) {
            require(eglMakeCurrent(display, bootstrap, bootstrap, context), "eglMakeCurrent(resize)");
            require(eglDestroySurface(display, window), "eglDestroySurface(resize)");
            window = EGL_NO_SURFACE;
        }
        if (resizeAvailable) {
            try {
                OutputWindow.load(apkPath);
                int result = OutputWindow.setBufferSize(destination, size.width(), size.height());
                if (result != 0) throw new IllegalStateException("Could not resize Surface: " + result);
                bufferSizeChanged = true;
            } catch (RuntimeException | LinkageError failure) {
                resizeAvailable = false;
                Diagnostics.warning(session + " using the native window size", failure);
            }
        }
        requestedWindow = size;
        window = eglCreateWindowSurface(display, eglConfig, destination, new int[]{EGL_NONE}, 0);
        if (window == EGL_NO_SURFACE) {
            int error = eglGetError();
            if ((error == EGL_BAD_ALLOC || error == EGL_BAD_NATIVE_WINDOW)
                    && !firstFrame && destinationIsValid()) {
                // The player can disconnect its previous producer after the setter returns.
                long now = SystemClock.uptimeMillis();
                if (retryWindowUntil == 0) retryWindowUntil = now + WINDOW_RETRY_TIMEOUT_MS;
                if (now < retryWindowUntil) {
                    retryWindowAt = now + WINDOW_RETRY_INTERVAL_MS;
                    handler.removeCallbacks(retryWindow);
                    handler.postAtTime(retryWindow, retryWindowAt);
                    return false;
                }
            }
            throw new IllegalStateException("eglCreateWindowSurface: EGL 0x" + Integer.toHexString(error));
        }
        retryWindowAt = retryWindowUntil = 0;
        handler.removeCallbacks(retryWindow);
        require(eglMakeCurrent(display, window, window, context), "eglMakeCurrent(window)");
        if (pipeline == null) pipeline = new GlPipeline(apkPath);
        return true;
    }

    private int windowSize(int key) {
        require(eglQuerySurface(display, window, key, dimension, 0) && dimension[0] > 0,
                "eglQuerySurface");
        return dimension[0];
    }

    private static boolean isHdr(SurfaceTexture texture) {
        if (android.os.Build.VERSION.SDK_INT < 33) return false;
        // Android's dataspace transfer is a five-bit field starting at bit 22.
        int transfer = texture.getDataSpace() & (31 << 22);
        return transfer == DataSpace.TRANSFER_ST2084 || transfer == DataSpace.TRANSFER_HLG;
    }

    private void report(long ended, long timestamp, long elapsed, boolean statusChanged) {
        long now = SystemClock.uptimeMillis();
        lastSubmitNs = ended;
        totalFrames++;
        long nominalInterval = output.nominalFrameInterval();
        FrameMetrics.Sample next = metrics.record(ended, timestamp, elapsed, nominalInterval);
        boolean newSample = next != sample;
        sample = next;
        if (newSample && now - loggedAt >= 5000) {
            loggedAt = now;
            Diagnostics.info(String.format(Locale.ROOT,
                    "%s stats: algorithm=%s submitted=%d submittedFps=%.1f estimatedDropped=%d avgMs=%.1f p95Ms=%.1f total=%d",
                    session, algorithm, sample.submitted(), sample.fps(), sample.estimatedDropped(),
                    sample.avgMs(), sample.p95Ms(), totalFrames));
        }
        if (windowStart == 0) windowStart = now;
        windowFrames++;
        windowCost += elapsed;
        if (statusChanged || newSample || statusAt == 0 || now - statusAt >= 560) {
            statusAt = now;
            showStatus();
        }
        boolean liveAction = renderingModel.isLiveAction() && algorithm.isLiveAction();
        if (now - windowStart < 1400 || windowFrames < (liveAction ? 2 : 12)) return;
        long budget = liveAction && nominalInterval > 0 ? nominalInterval : interval;
        boolean overloaded = windowCost / windowFrames > budget * 0.85;
        if (liveAction && sample != null && sample.estimatedDropped() > 0) {
            int dropped = sample.estimatedDropped();
            overloaded |= dropped > (sample.submitted() + dropped) * 0.05;
        }
        overloadedWindows = overloaded ? overloadedWindows + 1 : 0;
        windowStart = now;
        windowFrames = 0;
        windowCost = 0;
        if (overloadedWindows < 2) return;
        if (liveAction) {
            handleModelProblem(renderingModel.label + " 超出帧预算", null, false);
        } else if (renderingModel == UpscaleModel.FSRCNN) {
            if (algorithm == VideoAlgorithm.FSRCNNX || algorithm == VideoAlgorithm.FSRCNN_3X
                    || algorithm == VideoAlgorithm.FSRCNN_4X) {
                handleModelProblem("FSRCNN 超出帧预算", null, false);
            }
        } else if (renderingModel == UpscaleModel.FSR_1 && !lightFsr) {
            lightFsr = true;
            fallback = "FSR 1 降载";
            Diagnostics.info(session + " " + fallback + " output=" + plan.output());
        }
        overloadedWindows = 0;
    }

    private void showStatus() {
        output.frame(algorithm);
    }

    private boolean handleModelProblem(String reason, Throwable failure, boolean cannotRender) {
        if (settings.fsrcnnFallback() == Settings.FALLBACK_ORIGINAL) {
            fail(reason + "，已切换原画", failure);
            return false;
        }
        if (settings.fsrcnnFallback() == Settings.FALLBACK_FSR) {
            if (renderingModel.isLiveAction() && !cannotRender) pipeline.resetTextures();
            renderingModel = UpscaleModel.FSR_1;
            fallback = reason + "，已切换 FSR 1";
            if (failure == null) Diagnostics.info(session + " fallback=" + fallback);
            else Diagnostics.warning(session + " fallback=" + fallback, failure);
            return true;
        }
        // KEEP_MODEL tolerates soft limits. After a hard failure there will be no further
        // frames to present, so release the producer and give playback back to the player.
        if (cannotRender) {
            fail(reason + "，已切换原画", failure);
            return false;
        }
        if (modelProblems.add(reason) || failure != null) {
            if (failure == null) Diagnostics.info(session + " keep model: " + reason);
            else Diagnostics.warning(session + " keep model: " + reason, failure);
        }
        return true;
    }

    private void logPlan() {
        Diagnostics.info(session + " source=" + plan.source() + (sourceEstimated ? " (estimated)" : "") + " input=" + plan.input()
                + " screen=" + screenUsed + " output=" + plan.output() + " window=" + reportedWindow
                + " stages=" + reportedStages + " selectedModel=" + settings.model().label
                + " renderingModel=" + renderingModel.label + " algorithm=" + algorithm
                + " fallback=" + fallback + " modelProblems=" + modelProblems
                + (settings.model().isRemote() && !settings.remote().paired() ? " 未配对，继续本机处理" : ""));
    }

    private void fail(String reason, Throwable failure) {
        if (closed || retiring) return;
        Diagnostics.warning(session + " " + reason, failure);
        detachOutput();
        output.failed(reason);
    }

    // The player needs the window back before it can switch its decoder. Keep
    // the decoder's current BufferQueue alive until setOutputSurface returns.
    void afterOutputDetached(Runnable callback) {
        outputDetached.thenRun(callback);
        if (!closed) handler.post(this::detachOutput);
    }

    private void detachOutput() {
        if (closed || retiring) return;
        retiring = true;
        clearFirstFrameDeadline();
        handler.removeCallbacks(retryWindow);
        if (decoderTexture != null) release("input listener", () -> decoderTexture.setOnFrameAvailableListener(null));
        release("remote", this::stopRemote);
        if (window != EGL_NO_SURFACE) {
            release("output window", () -> {
                if (!eglMakeCurrent(display, bootstrap, bootstrap, context)) {
                    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                }
                eglDestroySurface(display, window);
                window = EGL_NO_SURFACE;
            });
        }
        resetBufferSize();
        // A player Looper can exit before processing the handoff callback.
        handler.postDelayed(this::close, 5000);
        outputDetached.complete(null);
    }

    private void resetBufferSize() {
        if (!bufferSizeChanged) return;
        bufferSizeChanged = false;
        if (destination.isValid()) release("buffer size", () -> OutputWindow.setBufferSize(destination, 0, 0));
    }

    void close() {
        if (!beginClose()) return;
        prepared.cancel(false);
        handler.removeCallbacksAndMessages(null);
        handler.post(this::dispose);
    }

    private synchronized boolean beginClose() {
        if (closed) return false;
        closed = true;
        return true;
    }

    void afterClose(Runnable callback) {
        close();
        whenClosed(callback);
    }

    void whenClosed(Runnable callback) {
        stopped.thenRun(callback);
    }

    private void release(String resource, Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException | LinkageError failure) {
            Diagnostics.warning(session + " releasing " + resource, failure);
        }
    }

    private void dispose() {
        clearFirstFrameDeadline();
        handler.removeCallbacks(retryWindow);
        try {
            release("remote", this::stopRemote);
            if (decoderSurface != null) release("decoder surface", decoderSurface::release);
            if (decoderTexture != null) release("decoder texture", decoderTexture::release);
            if (pipeline != null) release("pipeline", pipeline::close);
            if (oes != 0) release("external texture", () -> glDeleteTextures(1, new int[]{oes}, 0));
            if (display != EGL_NO_DISPLAY) {
                resetBufferSize();
                eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
                if (window != EGL_NO_SURFACE) eglDestroySurface(display, window);
                if (bootstrap != EGL_NO_SURFACE) eglDestroySurface(display, bootstrap);
                if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context);
                if (initialized) eglTerminate(display);
                eglReleaseThread();
            }
        } catch (RuntimeException | LinkageError failure) {
            Diagnostics.warning(session + " releasing EGL", failure);
        } finally {
            if (totalFrames > 0) Diagnostics.info(session + " ended totalSubmitted=" + totalFrames);
            outputDetached.complete(null);
            thread.quitSafely();
            stopped.complete(null);
        }
    }

    private static void require(boolean success, String action) {
        if (!success) throw new IllegalStateException(action + ": EGL 0x" + Integer.toHexString(eglGetError()));
    }
}
