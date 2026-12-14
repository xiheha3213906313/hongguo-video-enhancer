package dev.hongguo.enhancer;

import java.util.ArrayList;
import java.util.List;

public final class Resolution {
    public record Size(int width, int height) {
        public Size {
            if (width < 1 || height < 1) throw new IllegalArgumentException("Invalid dimensions");
        }

        public int shortEdge() { return Math.min(width, height); }
        public Size rotated() { return new Size(height, width); }
        @Override public String toString() { return width + "×" + height; }
    }

    public record Plan(Size source, Size input, Size output) {}
    static final int MAX_MODEL_SCALE = 4;

    static boolean needsUpscale(Size input, Size output) {
        return output.width() > input.width() || output.height() > input.height();
    }

    static int modelScale(Size input, Size output) {
        if (!needsUpscale(input, output)) return 1;
        for (int scale = 2; scale <= MAX_MODEL_SCALE; scale++) {
            if (output.width() <= (long) input.width() * scale
                    && output.height() <= (long) input.height() * scale) return scale;
        }
        return MAX_MODEL_SCALE + 1;
    }

    static Size limitToModel(Size input, Size output) {
        if (modelScale(input, output) <= MAX_MODEL_SCALE) return output;
        double factor = Math.min(MAX_MODEL_SCALE * (double) input.width() / output.width(),
                MAX_MODEL_SCALE * (double) input.height() / output.height());
        return scale(output, factor);
    }

    static List<Size> chain(Size source, List<Size> stages, Size window) {
        List<Size> result = new ArrayList<>(stages.size() + 2);
        if (source != null) result.add(source);
        Size previous = source;
        for (Size stage : stages) {
            if (!stage.equals(previous)) result.add(stage);
            previous = stage;
        }
        if (window != null && !window.equals(previous)) result.add(window);
        return result;
    }

    // A view's bounds already describe presentation orientation. Rotate only decoded dimensions.
    static Size frameSize(Size decoded, Size viewport, Size screen, boolean rotated) {
        if (decoded != null) return rotated ? decoded.rotated() : decoded;
        return viewport == null ? screen : viewport;
    }

    public static Plan plan(Size source, int inputLimit, int outputChoice, Size screen) {
        int shorter = source.shortEdge();
        Size input = shorter * 100L <= inputLimit * 105L ? source
                : scale(source, inputLimit / (double) shorter);
        int heightLimit = Math.max(screen.width(), screen.height());
        double screenScale = Math.min(screen.width() / (double) source.width(),
                heightLimit / (double) source.height());
        double outputScale = outputChoice == 0 ? screenScale
                : Math.min(screenScale, outputChoice / (double) shorter);
        return new Plan(source, input, scale(source, outputScale));
    }

    static Size scale(Size size, double scale) {
        // The epsilon only neutralizes rounding noise from dividing then multiplying.
        return new Size(Math.max(1, (int) Math.floor(size.width() * scale + 1e-7)),
                Math.max(1, (int) Math.floor(size.height() * scale + 1e-7)));
    }

    private Resolution() {}
}
