package dev.hongguo.enhancer;

import android.opengl.GLES11Ext;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipFile;

import static android.opengl.GLES30.*;
import static android.opengl.GLES31.GL_COMPUTE_SHADER;

final class GlPipeline implements AutoCloseable {
    static final int EXTERNAL = GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
    private static final String VERTEX = """
            #version 300 es
            precision highp float;
            out vec2 uv;
            void main() {
                uv = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
                gl_Position = vec4(uv * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    record Texture(int id, int framebuffer, int width, int height, int format) {
        Resolution.Size size() { return new Resolution.Size(width, height); }
    }
    record Result(Texture texture, VideoAlgorithm algorithm, List<Resolution.Size> stages) {}
    private final String apkPath;
    private final List<Texture> available = new ArrayList<>();
    private final List<Texture> allocated = new ArrayList<>();
    private final List<Integer> programs = new ArrayList<>();
    private final int maxTextureSize;
    private final int sourceProgram;
    private final int presentProgram;
    private final int easuProgram;
    private final int rcasProgram;
    private Fsrcnnx fsrcnnx;
    private FsrcnnSmall fsrcnnSmall;
    private LiveActionSr liveActionSr;
    private StatusIndicator statusIndicator;
    private boolean statusUnavailable;

    GlPipeline(String apkPath) throws IOException {
        this.apkPath = apkPath;
        int[] maximum = new int[1];
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, maximum, 0);
        maxTextureSize = maximum[0];
        try {
            sourceProgram = program(asset("source.frag"));
            presentProgram = program(asset("present.frag"));
            easuProgram = program(asset("easu.frag"));
            rcasProgram = program(asset("rcas.frag"));
        } catch (IOException | RuntimeException failure) {
            close();
            throw failure;
        }
    }

    Texture fromDecoder(int oes, float[] matrix, Resolution.Plan plan) {
        Resolution.Size source = plan.source();
        Resolution.Size input = plan.input();
        Texture result = acquire(input.width(), input.height(), GL_RGBA8);
        beginDecoderDraw(oes, matrix, result, result.width(), result.height());
        lowPass(sourceProgram, source.width(), source.height(), result.width(), result.height());
        draw();
        return result;
    }

    void presentOriginal(int oes, float[] matrix, int width, int height) {
        presentDecoded(oes, matrix, width, height, width, height);
    }

    void presentDecoded(int oes, float[] matrix, Resolution.Size source, Resolution.Size output) {
        presentDecoded(oes, matrix, source.width(), source.height(), output.width(), output.height());
    }

    private void presentDecoded(int oes, float[] matrix, int sourceWidth, int sourceHeight, int width, int height) {
        beginDecoderDraw(oes, matrix, null, width, height);
        lowPass(sourceProgram, sourceWidth, sourceHeight, width, height);
        draw();
        check("drawing the original frame");
    }

    private void beginDecoderDraw(int oes, float[] matrix, Texture target, int width, int height) {
        begin(sourceProgram, target, width, height);
        bind(sourceProgram, "picture", 0, EXTERNAL, oes);
        glUniformMatrix4fv(glGetUniformLocation(sourceProgram, "transform"), 1, false, matrix, 0);
    }

    Result renderFsrcnn(Texture input, int scale) throws IOException {
        if (scale == 1) return new Result(input, VideoAlgorithm.IDENTITY, List.of());
        checkSize(Math.multiplyExact(input.width(), scale), Math.multiplyExact(input.height(), scale));
        loadFsrcnn(scale);
        if (scale == 2) {
            Texture result = fsrcnnx.render(input);
            return new Result(result, VideoAlgorithm.FSRCNNX, List.of(result.size()));
        }
        Texture result = fsrcnnSmall.render(input, scale);
        VideoAlgorithm algorithm = scale == 3 ? VideoAlgorithm.FSRCNN_3X : VideoAlgorithm.FSRCNN_4X;
        return new Result(result, algorithm, List.of(result.size()));
    }

    private void loadFsrcnn(int scale) throws IOException {
        int programCount = programs.size();
        try {
            if (scale == 2 && fsrcnnx == null) fsrcnnx = new Fsrcnnx(this);
            if (scale > 2 && fsrcnnSmall == null) fsrcnnSmall = new FsrcnnSmall(this);
        } catch (IOException | RuntimeException failure) {
            discardProgramsFrom(programCount);
            throw failure;
        }
    }

    Result renderLiveAction(Texture input, UpscaleModel model, Resolution.Size target) throws IOException {
        if (liveActionSr == null) {
            int programCount = programs.size();
            try {
                liveActionSr = new LiveActionSr(this);
            } catch (IOException | RuntimeException failure) {
                discardProgramsFrom(programCount);
                throw failure;
            }
        }
        boolean quality = model == UpscaleModel.LIVE_ACTION_QUALITY;
        Texture image = liveActionSr.render(input, quality);
        if (!Resolution.needsUpscale(image.size(), target)) {
            VideoAlgorithm algorithm = quality ? VideoAlgorithm.LIVE_ACTION_QUALITY : VideoAlgorithm.LIVE_ACTION_BALANCED;
            return new Result(image, algorithm, List.of(image.size()));
        }
        Resolution.Size upscaleTarget = new Resolution.Size(Math.max(target.width(), image.width()),
                Math.max(target.height(), image.height()));
        Result finished = renderFsr(image, upscaleTarget, true);
        List<Resolution.Size> stages = new ArrayList<>(finished.stages().size() + 1);
        stages.add(image.size());
        stages.addAll(finished.stages());
        VideoAlgorithm algorithm = quality ? VideoAlgorithm.LIVE_ACTION_QUALITY_EASU : VideoAlgorithm.LIVE_ACTION_BALANCED_EASU;
        return new Result(finished.texture(), algorithm, List.copyOf(stages));
    }

    Result renderFsr(Texture image, Resolution.Size target, boolean lightFsr) {
        VideoAlgorithm algorithm = VideoAlgorithm.IDENTITY;
        List<Resolution.Size> stages = new ArrayList<>();
        if (target.width() < image.width() || target.height() < image.height()) {
            Texture output = resize(image, target.width(), target.height(), presentProgram);
            return new Result(output, VideoAlgorithm.RESIZE, List.of(output.size()));
        }
        while (target.width() > image.width() || target.height() > image.height()) {
            boolean useSimpleFinish = lightFsr && (target.width() > 2L * image.width()
                    || target.height() > 2L * image.height());
            image = resize(image, Math.min(target.width(), 2 * image.width()),
                    Math.min(target.height(), 2 * image.height()), easuProgram);
            stages.add(image.size());
            algorithm = VideoAlgorithm.EASU;
            if (useSimpleFinish) {
                Texture output = resize(image, target.width(), target.height(), presentProgram);
                stages.add(output.size());
                return new Result(output, algorithm, List.copyOf(stages));
            }
        }
        if (!lightFsr) {
            image = resize(image, target.width(), target.height(), rcasProgram);
            algorithm = algorithm == VideoAlgorithm.EASU ? VideoAlgorithm.FSR : VideoAlgorithm.RCAS;
        }
        return new Result(image, algorithm, List.copyOf(stages));
    }

    private Texture resize(Texture input, int width, int height, int program) {
        Texture output = acquire(width, height, GL_RGBA8);
        begin(program, output, width, height);
        bind(program, "picture", 0, GL_TEXTURE_2D, input.id());
        if (program == presentProgram) lowPass(program, input.width(), input.height(), width, height);
        draw();
        release(input);
        return output;
    }

    void present(Texture input, int width, int height) {
        begin(presentProgram, null, width, height);
        bind(presentProgram, "picture", 0, GL_TEXTURE_2D, input.id());
        lowPass(presentProgram, input.width(), input.height(), width, height);
        draw();
        release(input);
        check("drawing to the player surface");
    }

    void presentStatus(VideoAlgorithm algorithm, Resolution.Size source, List<Resolution.Size> stages,
            Resolution.Size window, FrameMetrics.Sample metrics, StatusIndicator.Layout layout, boolean detailed) {
        if (statusUnavailable) return;
        try {
            if (statusIndicator == null) statusIndicator = new StatusIndicator(program(StatusIndicator.FRAGMENT));
            statusIndicator.draw(algorithm, source, stages, window, metrics, layout, detailed);
        } catch (RuntimeException | LinkageError failure) {
            // A broken label or a transient view transform must not take down playback.
            statusUnavailable = true;
            Diagnostics.warning("状态角标不可用，继续处理视频", failure);
        }
    }

    void resetTextures() {
        if (liveActionSr != null) liveActionSr.releaseFeatures();
        for (Texture texture : allocated) {
            glDeleteFramebuffers(1, new int[]{texture.framebuffer()}, 0);
            glDeleteTextures(1, new int[]{texture.id()}, 0);
        }
        allocated.clear();
        available.clear();
    }

    Texture acquire(int width, int height, int format) {
        checkSize(width, height);
        for (int i = 0; i < available.size(); i++) {
            Texture texture = available.get(i);
            if (texture.width() == width && texture.height() == height && texture.format() == format) {
                available.remove(i);
                return texture;
            }
        }
        int texture = texture(GL_TEXTURE_2D);
        int[] framebuffer = new int[1];
        try {
            glTexStorage2D(GL_TEXTURE_2D, 1, format, width, height);
            glGenFramebuffers(1, framebuffer, 0);
            glBindFramebuffer(GL_FRAMEBUFFER, framebuffer[0]);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
            int status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
            check("allocating " + width + "×" + height);
            if (status != GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException("Framebuffer unavailable: 0x" + Integer.toHexString(status));
            }
        } catch (RuntimeException failure) {
            glDeleteFramebuffers(1, framebuffer, 0);
            glDeleteTextures(1, new int[]{texture}, 0);
            throw failure;
        }
        Texture result = new Texture(texture, framebuffer[0], width, height, format);
        allocated.add(result);
        return result;
    }

    void release(Texture texture) { available.add(texture); }

    int maxTextureSize() { return maxTextureSize; }

    void checkSize(int width, int height) {
        if (width < 1 || height < 1 || width > maxTextureSize || height > maxTextureSize) {
            throw new IllegalStateException("Texture " + width + "×" + height + " exceeds " + maxTextureSize);
        }
    }

    static int texture(int target) {
        int[] result = new int[1];
        glGenTextures(1, result, 0);
        glActiveTexture(GL_TEXTURE0);
        glBindTexture(target, result[0]);
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return result[0];
    }

    static void begin(int program, Texture output, int width, int height) {
        glBindFramebuffer(GL_FRAMEBUFFER, output == null ? 0 : output.framebuffer());
        glViewport(0, 0, width, height);
        glUseProgram(program);
    }

    static void bind(int program, String name, int unit, int target, int texture) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glBindTexture(target, texture);
        glUniform1i(glGetUniformLocation(program, name), unit);
    }

    static void draw() { glDrawArrays(GL_TRIANGLES, 0, 3); }

    private static void lowPass(int program, int fromW, int fromH, int toW, int toH) {
        glUniform2f(glGetUniformLocation(program, "stepUv"),
                fromW > toW ? (2f / 5f) / toW : 0,
                fromH > toH ? (2f / 5f) / toH : 0);
    }

    String asset(String name) throws IOException {
        return new String(assetBytes("shaders/" + name), StandardCharsets.UTF_8);
    }

    byte[] assetBytes(String name) throws IOException {
        String path = "assets/" + name;
        IOException failed = null;
        if (apkPath != null) {
            try (ZipFile apk = new ZipFile(apkPath)) {
                var entry = apk.getEntry(path);
                if (entry == null) throw new IOException("Missing asset: " + name);
                try (InputStream in = apk.getInputStream(entry)) {
                    return readAsset(in);
                }
            } catch (IOException | SecurityException unavailable) {
                failed = new IOException("Cannot read module asset: " + name, unavailable);
            }
        }
        // Some LSPosed loaders can still open the embedded assets when direct APK access fails.
        try (InputStream in = GlPipeline.class.getResourceAsStream("/" + path)) {
            if (in != null) return readAsset(in);
        }
        throw failed != null ? failed : new IOException("Missing module asset: " + name);
    }

    private static byte[] readAsset(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        for (int read; (read = in.read(buffer)) != -1;) {
            if (out.size() + read > 2 * 1024 * 1024) throw new IOException("Module asset too large");
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    int program(String fragment) {
        int vert = compile(GL_VERTEX_SHADER, VERTEX);
        int frag = 0;
        try {
            frag = compile(GL_FRAGMENT_SHADER, fragment);
            return linkProgram(vert, frag);
        } finally {
            glDeleteShader(vert);
            if (frag != 0) glDeleteShader(frag);
        }
    }

    int computeProgram(String source) {
        int shader = compile(GL_COMPUTE_SHADER, source);
        try {
            return linkProgram(shader);
        } finally {
            glDeleteShader(shader);
        }
    }

    private int linkProgram(int... shaders) {
        int result = glCreateProgram();
        try {
            for (int shader : shaders) glAttachShader(result, shader);
            glLinkProgram(result);
            int[] status = new int[1];
            glGetProgramiv(result, GL_LINK_STATUS, status, 0);
            if (status[0] != GL_TRUE) throw new IllegalStateException(glGetProgramInfoLog(result));
            programs.add(result);
            return result;
        } catch (RuntimeException failure) {
            if (result != 0) glDeleteProgram(result);
            throw failure;
        }
    }

    private void discardProgramsFrom(int index) {
        while (programs.size() > index) glDeleteProgram(programs.remove(programs.size() - 1));
    }

    private static int compile(int type, String text) {
        int shader = glCreateShader(type);
        glShaderSource(shader, text);
        glCompileShader(shader);
        int[] status = new int[1];
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0);
        if (status[0] != GL_TRUE) {
            String log = glGetShaderInfoLog(shader);
            glDeleteShader(shader);
            throw new IllegalStateException(log);
        }
        return shader;
    }

    static void check(String stage) {
        int error = glGetError();
        if (error != GL_NO_ERROR) throw new IllegalStateException(stage + ": GL 0x"
                + Integer.toHexString(error));
    }

    @Override public void close() {
        if (statusIndicator != null) statusIndicator.close();
        if (fsrcnnSmall != null) fsrcnnSmall.close();
        resetTextures();
        if (liveActionSr != null) liveActionSr.close();
        discardProgramsFrom(0);
    }
}
