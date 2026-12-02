package dev.hongguo.enhancer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static android.opengl.GLES30.*;

final class FsrcnnSmall implements AutoCloseable {
    private static final int[] KERNELS = {5, 1, 3, 1, 1};
    private static final int[] CHANNELS = {1, 32, 5, 5, 32};
    private final GlPipeline gpu;
    private final int[] programs = new int[KERNELS.length];
    private final int[][] weightsByScale = new int[2][];
    private final int merge;

    FsrcnnSmall(GlPipeline gpu) throws IOException {
        this.gpu = gpu;
        String convolution = gpu.asset("fsrcnn-small.frag");
        for (int i = 0; i < programs.length; i++) {
            String defines = "#define KERNEL " + KERNELS[i] + "\n#define CHANNELS " + CHANNELS[i];
            programs[i] = gpu.program(convolution.replace("#version 300 es", "#version 300 es\n" + defines));
        }
        merge = gpu.program(gpu.asset("merge.frag").replace("#version 300 es",
                "#version 300 es\n#define FSRCNN_SMALL"));
    }

    GlPipeline.Texture render(GlPipeline.Texture input, int scale) throws IOException {
        int width = input.width();
        int height = input.height();
        int resultWidth = Math.multiplyExact(width, scale);
        int resultHeight = Math.multiplyExact(height, scale);
        gpu.checkSize(resultWidth, resultHeight);
        int[] groups = {8, 2, 2, 8, (scale * scale + 3) / 4};
        int[] columns = new int[groups.length];
        for (int i = 0; i < groups.length; i++) {
            columns[i] = atlasColumns(width, height, groups[i]);
        }
        int[] weights = weights(scale, groups);
        GlPipeline.Texture features = input;
        int inputColumns = 1;
        for (int i = 0; i < programs.length; i++) {
            int rows = (groups[i] + columns[i] - 1) / columns[i];
            GlPipeline.Texture next = gpu.acquire(width * columns[i], height * rows, GL_RGBA16F);
            int program = programs[i];
            GlPipeline.begin(program, next, next.width(), next.height());
            GlPipeline.bind(program, "features", 0, GL_TEXTURE_2D, features.id());
            GlPipeline.bind(program, "weights", 1, GL_TEXTURE_2D, weights[i]);
            glUniform2i(glGetUniformLocation(program, "tileSize"), width, height);
            glUniform1i(glGetUniformLocation(program, "inputColumns"), inputColumns);
            glUniform1i(glGetUniformLocation(program, "outputColumns"), columns[i]);
            glUniform1i(glGetUniformLocation(program, "outputGroups"), groups[i]);
            GlPipeline.draw();
            if (features != input) gpu.release(features);
            features = next;
            inputColumns = columns[i];
        }
        GlPipeline.Texture result = gpu.acquire(resultWidth, resultHeight, GL_RGBA8);
        GlPipeline.begin(merge, result, resultWidth, resultHeight);
        GlPipeline.bind(merge, "picture", 0, GL_TEXTURE_2D, input.id());
        GlPipeline.bind(merge, "lumaTexture", 1, GL_TEXTURE_2D, features.id());
        glUniform1i(glGetUniformLocation(merge, "scale"), scale);
        glUniform1i(glGetUniformLocation(merge, "columns"), inputColumns);
        glUniform2i(glGetUniformLocation(merge, "tileSize"), width, height);
        GlPipeline.draw();
        gpu.release(features);
        gpu.release(input);
        GlPipeline.check("running FSRCNN-small " + scale + "×");
        return result;
    }

    private int atlasColumns(int width, int height, int groups) {
        int selected = 0;
        long shortest = Long.MAX_VALUE;
        for (int columns = 1; columns <= groups; columns++) {
            if (groups % columns != 0) continue;
            long atlasWidth = (long) width * columns;
            long atlasHeight = (long) height * (groups / columns);
            long longest = Math.max(atlasWidth, atlasHeight);
            if (longest <= gpu.maxTextureSize() && longest < shortest) {
                shortest = longest;
                selected = columns;
            }
        }
        if (selected == 0) {
            throw new IllegalStateException("FSRCNN feature atlas exceeds " + gpu.maxTextureSize());
        }
        return selected;
    }

    private int[] weights(int scale, int[] groups) throws IOException {
        int[] existing = weightsByScale[scale - 3];
        if (existing != null) return existing;
        byte[] bytes = gpu.assetBytes("models/fsrcnn-small-x" + scale + ".bin");
        int expected = 0;
        for (int i = 0; i < groups.length; i++) expected += weightWidth(i) * groups[i] * 16;
        if (bytes.length != expected) throw new IOException("Invalid FSRCNN-small weight length");
        ByteBuffer data = ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
        ByteBuffer values = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        while (values.hasRemaining()) data.putFloat(values.getFloat());
        data.flip();
        int[] textures = new int[groups.length];
        try {
            for (int i = 0; i < textures.length; i++) {
                textures[i] = GlPipeline.texture(GL_TEXTURE_2D);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, weightWidth(i), groups[i], 0, GL_RGBA,
                        GL_FLOAT, data.slice().order(ByteOrder.nativeOrder()).asFloatBuffer());
                GlPipeline.check("uploading FSRCNN-small weights");
                data.position(data.position() + weightWidth(i) * groups[i] * 16);
            }
        } catch (RuntimeException failure) {
            glDeleteTextures(textures.length, textures, 0);
            throw failure;
        }
        weightsByScale[scale - 3] = textures;
        return textures;
    }

    private static int weightWidth(int layer) {
        return KERNELS[layer] * KERNELS[layer] * CHANNELS[layer] + 2;
    }

    @Override public void close() {
        for (int[] textures : weightsByScale) {
            if (textures != null) glDeleteTextures(textures.length, textures, 0);
        }
    }
}
