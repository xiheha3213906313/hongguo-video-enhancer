package dev.hongguo.enhancer;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.opengl.GLUtils;

import java.util.List;
import java.util.Locale;

import static android.opengl.GLES30.*;

final class StatusIndicator implements AutoCloseable {
    static final String FRAGMENT = """
            #version 300 es
            precision highp float;
            uniform sampler2D badge;
            uniform vec3 displayX;
            uniform vec3 displayY;
            uniform vec4 badgeRect;
            in vec2 uv;
            out vec4 color;
            void main() {
                vec3 pixel = vec3(uv.x, 1.0 - uv.y, 1.0);
                vec2 displayPixel = vec2(dot(displayX, pixel), dot(displayY, pixel));
                vec2 badgeUv = (displayPixel - badgeRect.xy) / badgeRect.zw;
                if (any(lessThan(badgeUv, vec2(0.0))) || any(greaterThanEqual(badgeUv, vec2(1.0)))) discard;
                color = texture(badge, badgeUv);
            }
            """;

    // Affine mapping from normalized video-buffer coordinates to the root view's display pixels.
    record Layout(float xx, float xy, float tx, float yx, float yy, float ty,
                  int left, int top, int right, int bottom, float density, float smallText, float detailedText) {
        static Layout fullFrame(Resolution.Size window) {
            return new Layout(window.width(), 0, 0, 0, window.height(), 0,
                    0, 0, window.width(), window.height(), 1, 11, 12);
        }

        boolean valid() {
            float determinant = xx * yy - xy * yx;
            return Float.isFinite(determinant) && Math.abs(determinant) > 1e-6f
                    && Float.isFinite(tx) && Float.isFinite(ty) && right > left && bottom > top
                    && density > 0 && smallText > 0 && detailedText > 0;
        }
    }

    private record Caption(VideoAlgorithm algorithm, Resolution.Size source,
                           List<Resolution.Size> stages, FrameMetrics.Sample metrics) {}

    private final int program;
    private final int texture;
    private final int displayX;
    private final int displayY;
    private final int badgeRect;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Typeface titleTypeface = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    private final Typeface bodyTypeface = Typeface.create("sans-serif", Typeface.NORMAL);
    private Caption caption;
    private Layout layout;
    private Resolution.Size window;
    private int left, top, width, height;
    private int clipX, clipY, clipWidth, clipHeight;

    StatusIndicator(int program) {
        this.program = program;
        texture = GlPipeline.texture(GL_TEXTURE_2D);
        displayX = glGetUniformLocation(program, "displayX");
        displayY = glGetUniformLocation(program, "displayY");
        badgeRect = glGetUniformLocation(program, "badgeRect");
    }

    void draw(VideoAlgorithm algorithm, Resolution.Size source, List<Resolution.Size> stages,
            Resolution.Size window, FrameMetrics.Sample metrics, Layout layout, boolean detailed) {
        if (layout == null) layout = Layout.fullFrame(window);
        if (!layout.valid()) return;
        Caption next = detailed ? new Caption(algorithm, source, stages, metrics)
                : new Caption(algorithm, null, List.of(), null);
        if (!next.equals(caption) || !window.equals(this.window) || !layout.equals(this.layout)) {
            upload(label(algorithm, source, stages, window, metrics, detailed), window, layout, detailed);
            caption = next;
            this.window = window;
            this.layout = layout;
        }

        GlPipeline.begin(program, null, window.width(), window.height());
        GlPipeline.bind(program, "badge", 0, GL_TEXTURE_2D, texture);
        glUniform3f(displayX, layout.xx(), layout.xy(), layout.tx());
        glUniform3f(displayY, layout.yx(), layout.yy(), layout.ty());
        glUniform4f(badgeRect, left, top, width, height);
        glScissor(clipX, clipY, clipWidth, clipHeight);
        glEnable(GL_SCISSOR_TEST);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        try {
            GlPipeline.draw();
        } finally {
            glDisable(GL_BLEND);
            glDisable(GL_SCISSOR_TEST);
        }
        GlPipeline.check("drawing the frame status indicator");
    }

    static String label(VideoAlgorithm algorithm, Resolution.Size source, List<Resolution.Size> stages,
            Resolution.Size window, FrameMetrics.Sample metrics, boolean detailed) {
        if (!detailed) return algorithm.shortLabel;
        StringBuilder text = new StringBuilder(algorithm.label);
        List<Resolution.Size> sizes = Resolution.chain(source, stages, window);
        for (int i = 0; i < sizes.size(); i++) {
            text.append(i == 0 ? "\n" : " → ").append(sizes.get(i));
        }
        if (metrics != null) {
            text.append(String.format(Locale.ROOT, "\nSubmit %.1f FPS", metrics.fps()));
            if (metrics.estimatedDropped() >= 0) text.append(" · ~").append(metrics.estimatedDropped()).append(" dropped");
            text.append(String.format(Locale.ROOT, "\nAvg %.1f ms · P95 %.1f ms", metrics.avgMs(), metrics.p95Ms()));
        }
        return text.toString();
    }

    private void upload(String label, Resolution.Size window, Layout layout, boolean detailed) {
        String[] lines = label.split("\n");
        float dp = layout.density();
        float textSize = detailed ? layout.detailedText() : layout.smallText();
        int visibleWidth = layout.right() - layout.left();
        int visibleHeight = layout.bottom() - layout.top();
        int inset = Math.max(0, Math.min(Math.round(12 * dp), Math.min(visibleWidth, visibleHeight) / 5));
        int availableWidth = Math.max(1, visibleWidth - 2 * inset);
        int availableHeight = Math.max(1, visibleHeight - 2 * inset);

        paint.setTextSize(textSize);
        paint.setTypeface(bodyTypeface);
        Paint.FontMetrics font = paint.getFontMetrics();
        float lineHeight = font.descent - font.ascent + 2 * dp;
        float fit = Math.min(1, Math.min(availableWidth / (textWidth(lines) + 14 * dp),
                availableHeight / (lineHeight * lines.length + 10 * dp)));
        paint.setTextSize(textSize * fit);
        paint.setTypeface(bodyTypeface);
        float paddingX = 7 * dp * fit;
        float paddingY = 5 * dp * fit;
        font = paint.getFontMetrics();
        lineHeight = font.descent - font.ascent + 2 * dp * fit;
        width = Math.max(1, Math.min(availableWidth, (int) Math.ceil(textWidth(lines) + 2 * paddingX)));
        height = Math.max(1, Math.min(availableHeight, (int) Math.ceil(lineHeight * lines.length + 2 * paddingY)));
        left = layout.right() - inset - width;
        top = layout.top() + inset;
        updateScissor(window, layout);

        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            paint.setColor(detailed ? 0xe51a2b29 : 0xcf212525);
            float radius = 3 * dp * fit;
            canvas.drawRoundRect(0, 0, width, height, radius, radius, paint);
            paint.setColor(Color.WHITE);
            float baseline = paddingY - font.ascent;
            for (int i = 0; i < lines.length; i++) {
                paint.setTypeface(i == 0 ? titleTypeface : bodyTypeface);
                canvas.drawText(lines[i], paddingX, baseline + i * lineHeight, paint);
            }
            glActiveTexture(GL_TEXTURE0);
            glBindTexture(GL_TEXTURE_2D, texture);
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0);
            GlPipeline.check("uploading the frame status indicator");
        } finally {
            bitmap.recycle();
        }
    }

    private void updateScissor(Resolution.Size window, Layout layout) {
        Matrix mapping = new Matrix();
        mapping.setValues(new float[]{layout.xx(), layout.xy(), layout.tx(),
                layout.yx(), layout.yy(), layout.ty(), 0, 0, 1});
        Matrix inverse = new Matrix();
        if (!mapping.invert(inverse)) throw new IllegalStateException("Invalid frame status transform");
        RectF area = new RectF(left, top, left + width, top + height);
        inverse.mapRect(area);
        int right = Math.min(window.width(), (int) Math.ceil(area.right * window.width()));
        int upper = Math.min(window.height(), (int) Math.ceil((1 - area.top) * window.height()));
        clipX = Math.max(0, (int) Math.floor(area.left * window.width()));
        clipY = Math.max(0, (int) Math.floor((1 - area.bottom) * window.height()));
        clipWidth = Math.max(0, right - clipX);
        clipHeight = Math.max(0, upper - clipY);
    }

    private float textWidth(String[] lines) {
        float measured = 0;
        for (int i = 0; i < lines.length; i++) {
            paint.setTypeface(i == 0 ? titleTypeface : bodyTypeface);
            measured = Math.max(measured, paint.measureText(lines[i]));
        }
        return measured;
    }

    @Override public void close() {
        glDeleteTextures(1, new int[]{texture}, 0);
    }
}
