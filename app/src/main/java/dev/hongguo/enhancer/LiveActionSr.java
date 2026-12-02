package dev.hongguo.enhancer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static android.opengl.GLES31.*;

final class LiveActionSr implements AutoCloseable {
    private static final int CONVOLUTIONS = 7;
    private static final int BARRIER = GL_SHADER_IMAGE_ACCESS_BARRIER_BIT | GL_TEXTURE_FETCH_BARRIER_BIT;

    private record Kernel(int program, int size, int offset, int inputGroups) {
        Kernel(int program) {
            this(program, glGetUniformLocation(program, "frameSize"),
                    glGetUniformLocation(program, "weightOffset"), glGetUniformLocation(program, "inputGroups"));
        }
    }

    private final GlPipeline gpu;
    private final Kernel first;
    private final Kernel hidden;
    private final Kernel last;
    private final int merge;
    private final int[] weights = new int[2];
    private final int[] features = new int[2];
    private Resolution.Size featureSize;
    private int featureGroups;

    LiveActionSr(GlPipeline gpu) throws IOException {
        this.gpu = gpu;
        int[] version = new int[1];
        glGetIntegerv(GL_MINOR_VERSION, version, 0);
        if (version[0] < 1) throw new IllegalStateException("真人超分需要 OpenGL ES 3.1");
        String convolution = gpu.asset("live-action-sr.comp");
        first = new Kernel(gpu.computeProgram(convolution.replace("#version 310 es",
                "#version 310 es\n#define FIRST_LAYER")));
        hidden = new Kernel(gpu.computeProgram(convolution));
        last = new Kernel(gpu.computeProgram(convolution.replace("#version 310 es",
                "#version 310 es\n#define FINAL_LAYER")));
        merge = gpu.program(gpu.asset("live-action-sr-merge.frag"));
    }

    GlPipeline.Texture render(GlPipeline.Texture input, boolean quality) throws IOException {
        int width = input.width();
        int height = input.height();
        int doubleWidth = Math.multiplyExact(width, 2);
        int doubleHeight = Math.multiplyExact(height, 2);
        gpu.checkSize(doubleWidth, doubleHeight);
        int groups = quality ? 8 : 4;
        int modelWeights = loadWeights(quality, groups);
        ensureFeatures(input.size(), groups);

        int offset = 0;
        int inputGroups = 1;
        int outputTexture = 0;
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, modelWeights);
        // The same feature storage may have been sampled by the preceding frame's merge.
        glMemoryBarrier(BARRIER);
        for (int layer = 0; layer < CONVOLUTIONS; layer++) {
            boolean firstLayer = layer == 0;
            boolean lastLayer = layer == CONVOLUTIONS - 1;
            Kernel kernel = firstLayer ? first : lastLayer ? last : hidden;
            int outputGroups = lastLayer ? 1 : groups;
            glUseProgram(kernel.program());
            glUniform2i(kernel.size(), width, height);
            glUniform1i(kernel.offset(), offset);
            glUniform1i(kernel.inputGroups(), inputGroups);
            glActiveTexture(GL_TEXTURE0);
            if (firstLayer) glBindTexture(GL_TEXTURE_2D, input.id());
            else glBindTexture(GL_TEXTURE_2D_ARRAY, features[1 - outputTexture]);
            glBindImageTexture(0, features[outputTexture], 0, true, 0, GL_WRITE_ONLY, GL_RGBA16F);
            // Each 8×4 workgroup covers 32×4 pixels and four output channels.
            glDispatchCompute((width + 31) / 32, (height + 3) / 4, outputGroups);
            glMemoryBarrier(BARRIER);
            offset += outputGroups * (1 + 9 * (firstLayer ? 1 : inputGroups * 4));
            inputGroups = outputGroups;
            outputTexture = 1 - outputTexture;
        }
        glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, 0);
        GlPipeline.check("running LiveActionSR convolutions");

        GlPipeline.Texture result = gpu.acquire(doubleWidth, doubleHeight, GL_RGBA8);
        GlPipeline.begin(merge, result, doubleWidth, doubleHeight);
        GlPipeline.bind(merge, "picture", 0, GL_TEXTURE_2D, input.id());
        GlPipeline.bind(merge, "residual", 1, GL_TEXTURE_2D_ARRAY, features[1 - outputTexture]);
        GlPipeline.draw();
        gpu.release(input);
        GlPipeline.check("merging LiveActionSR frame");
        return result;
    }

    private int loadWeights(boolean quality, int groups) throws IOException {
        int index = quality ? 1 : 0;
        if (weights[index] != 0) return weights[index];
        String profile = quality ? "quality" : "balanced";
        byte[] bytes = gpu.assetBytes("models/live-action-sr-" + profile + ".bin");
        int hiddenStride = 1 + 36 * groups;
        int expected = (groups * 10 + (5 * groups + 1) * hiddenStride) * 16;
        if (bytes.length != expected) throw new IOException("Invalid LiveActionSR " + profile + " weights");
        var packed = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder()).asFloatBuffer();
        packed.put(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()).flip();
        int[] buffer = new int[1];
        glGenBuffers(1, buffer, 0);
        try {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, buffer[0]);
            glBufferData(GL_SHADER_STORAGE_BUFFER, bytes.length, packed, GL_STATIC_DRAW);
            GlPipeline.check("uploading LiveActionSR " + profile + " weights");
        } catch (RuntimeException failure) {
            glDeleteBuffers(1, buffer, 0);
            throw failure;
        } finally {
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, 0);
        }
        weights[index] = buffer[0];
        return buffer[0];
    }

    private void ensureFeatures(Resolution.Size size, int groups) {
        if (size.equals(featureSize) && groups == featureGroups) return;
        releaseFeatures();
        try {
            for (int i = 0; i < features.length; i++) {
                features[i] = GlPipeline.texture(GL_TEXTURE_2D_ARRAY);
                glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D_ARRAY, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexStorage3D(GL_TEXTURE_2D_ARRAY, 1, GL_RGBA16F, size.width(), size.height(), groups);
                GlPipeline.check("allocating LiveActionSR feature maps " + size);
            }
        } catch (RuntimeException failure) {
            releaseFeatures();
            throw failure;
        }
        featureSize = size;
        featureGroups = groups;
    }

    void releaseFeatures() {
        if (features[0] != 0 || features[1] != 0) glDeleteTextures(features.length, features, 0);
        features[0] = features[1] = 0;
        featureSize = null;
    }

    @Override public void close() {
        releaseFeatures();
        glDeleteBuffers(weights.length, weights, 0);
    }
}
