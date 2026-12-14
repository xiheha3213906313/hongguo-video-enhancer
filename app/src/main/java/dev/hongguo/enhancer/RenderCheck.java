package dev.hongguo.enhancer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Exercises the real SurfaceTexture → EGL → BufferQueue path without a player or network. */
final class RenderCheck implements EglRenderer.Output {
    private static final Resolution.Size INPUT = new Resolution.Size(144, 256);
    private static final Resolution.Size OUTPUT = new Resolution.Size(288, 512);
    private final Context app;
    private final CompletableFuture<VideoAlgorithm> submitted = new CompletableFuture<>();
    private final CompletableFuture<Void> received = new CompletableFuture<>();

    private RenderCheck(Context app) { this.app = app; }

    static String run(Context context, Settings settings) {
        try {
            return new RenderCheck(context.getApplicationContext()).check(settings);
        } catch (TimeoutException timeout) {
            Diagnostics.warning("本机渲染自检超时", timeout);
            return "自检超时，未能确认输出帧。请查看诊断日志。";
        } catch (Exception | LinkageError failure) {
            Throwable cause = failure.getCause() == null ? failure : failure.getCause();
            Diagnostics.warning("本机渲染自检失败", cause);
            return "自检失败 · " + cause.getClass().getSimpleName()
                    + (cause.getMessage() == null ? "" : " · " + cause.getMessage());
        }
    }

    private String check(Settings settings) throws Exception {
        boolean remote = settings.model().isRemote();
        UpscaleModel model = remote ? UpscaleModel.FSR_1 : settings.model();
        // Do not let automatic fallback mask a model failure.
        Settings test = new Settings(model, 540, 1080, settings.detailed(), Settings.KEEP_MODEL);
        SurfaceTexture sink = new SurfaceTexture(false);
        sink.setDefaultBufferSize(OUTPUT.width(), OUTPUT.height());
        sink.setOnFrameAvailableListener(ignored -> received.complete(null), new Handler(Looper.getMainLooper()));
        Surface window = new Surface(sink);
        EglRenderer renderer = null;
        Runnable release = () -> {
            window.release();
            sink.release();
        };
        try {
            renderer = new EglRenderer(window, test, this, app.getPackageCodePath(), "selfTest");
            Surface source = renderer.awaitInput(3000);
            renderer.accepted();
            Canvas canvas = source.lockCanvas(null);
            try {
                canvas.drawColor(0xff20536b);
                Paint paint = new Paint();
                paint.setColor(0xffffd292);
                canvas.drawCircle(INPUT.width() / 2f, INPUT.height() / 2f, 48, paint);
            } finally {
                source.unlockCanvasAndPost(canvas);
            }
            VideoAlgorithm algorithm = submitted.get(8, TimeUnit.SECONDS);
            received.get(2, TimeUnit.SECONDS);
            return "已收到测试帧 · " + algorithm.label + " · " + INPUT + " → " + OUTPUT
                    + (remote ? "。本次仅检查手机端 FSR 1。" : "。");
        } finally {
            if (renderer != null) renderer.afterClose(release);
            else release.run();
        }
    }

    @Override public Context context() { return app; }
    @Override public boolean canStream() { return false; }
    @Override public Resolution.Size screen() { return OUTPUT; }
    @Override public Resolution.Size viewport() { return OUTPUT; }
    @Override public Resolution.Size source() { return INPUT; }
    @Override public long nominalFrameInterval() { return 0; }
    @Override public int thermalStatus() { return 0; }
    @Override public StatusIndicator.Layout statusLayout() { return null; }
    @Override public boolean canPresent() { return true; }
    @Override public void frame(VideoAlgorithm algorithm) { submitted.complete(algorithm); }
    @Override public void failed(String reason) { submitted.completeExceptionally(new IllegalStateException(reason)); }
}
