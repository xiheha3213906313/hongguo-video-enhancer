package dev.hongguo.enhancer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static android.opengl.GLES30.*;

final class Fsrcnnx {
    private record Pass(int program, List<String> inputs, String output, boolean upscale) {}
    private static final String HEADER = """
            #version 300 es
            precision highp float;
            precision highp int;
            in vec2 uv;
            out vec4 color;
            const vec3 lumaWeights = vec3(0.2126, 0.7152, 0.0722);
            """;
    private final GlPipeline gpu;
    private final List<Pass> passes = new ArrayList<>();
    private final int merge;

    Fsrcnnx(GlPipeline gpu) throws IOException {
        this.gpu = gpu;
        String source = gpu.asset("fsrcnnx.glsl");
        for (String section : source.split("(?m)^//!HOOK LUMA\\s*$")) {
            int shader = section.indexOf("vec4 hook()");
            if (shader < 0) continue;
            List<String> inputs = new ArrayList<>();
            String output = null;
            boolean upscale = false;
            for (String line : section.substring(0, shader).split("\\R")) {
                if (line.startsWith("//!BIND ")) inputs.add(line.substring(8).trim());
                if (line.startsWith("//!SAVE ")) output = line.substring(8).trim();
                if (line.startsWith("//!WIDTH ")) upscale = true;
            }
            if (inputs.isEmpty() || (output == null && !upscale)) {
                throw new IOException("Unexpected FSRCNNX shader pass");
            }
            StringBuilder fragment = new StringBuilder(HEADER);
            for (String name : inputs) addSampler(fragment, name);
            fragment.append(section.substring(shader)).append("\nvoid main() { color = hook(); }\n");
            passes.add(new Pass(gpu.program(fragment.toString()), List.copyOf(inputs),
                    upscale ? "OUTPUT" : output, upscale));
        }
        if (passes.size() != 14 || !passes.get(passes.size() - 1).upscale()) {
            throw new IOException("Unexpected FSRCNNX pass count");
        }
        merge = gpu.program(gpu.asset("merge.frag"));
    }

    GlPipeline.Texture render(GlPipeline.Texture input) {
        Map<String, GlPipeline.Texture> data = new HashMap<>();
        data.put("LUMA", input);
        for (Pass pass : passes) {
            int factor = pass.upscale() ? 2 : 1;
            GlPipeline.Texture next = gpu.acquire(factor * input.width(), factor * input.height(), GL_RGBA16F);
            GlPipeline.begin(pass.program(), next, next.width(), next.height());
            int unit = 0;
            for (String bind : pass.inputs()) {
                GlPipeline.bind(pass.program(), bind, unit++, GL_TEXTURE_2D, data.get(bind).id());
            }
            GlPipeline.draw();
            GlPipeline.Texture old = data.put(pass.output(), next);
            if (old != null) gpu.release(old);
        }
        GlPipeline.Texture luma = data.get("OUTPUT");
        GlPipeline.Texture result = gpu.acquire(luma.width(), luma.height(), GL_RGBA8);
        GlPipeline.begin(merge, result, result.width(), result.height());
        GlPipeline.bind(merge, "picture", 0, GL_TEXTURE_2D, input.id());
        GlPipeline.bind(merge, "lumaTexture", 1, GL_TEXTURE_2D, luma.id());
        GlPipeline.draw();
        for (GlPipeline.Texture texture : data.values()) gpu.release(texture);
        GlPipeline.check("running FSRCNNX");
        return result;
    }

    private static void addSampler(StringBuilder shader, String name) {
        shader.append("uniform sampler2D ").append(name).append(";\n")
                .append("#define ").append(name).append("_pos uv\n")
                .append("#define ").append(name).append("_size vec2(textureSize(").append(name).append(", 0))\n")
                .append("#define ").append(name).append("_pt (1.0 / ").append(name).append("_size)\n")
                .append("#define ").append(name).append("_tex(p) texture(").append(name).append(", p)\n");
        shader.append("vec4 read_").append(name).append("(vec2 offset) {\n")
                .append("  ivec2 size = textureSize(").append(name).append(", 0);\n")
                .append("  return texelFetch(").append(name)
                .append(", clamp(ivec2(uv * vec2(size)) + ivec2(offset), ivec2(0), size - 1), 0);\n}\n");
        if (name.equals("LUMA")) {
            shader.append("#define LUMA_texOff(p) dot(read_LUMA(vec2(p)).rgb, lumaWeights)\n");
        } else {
            // FSRCNNX uses both vec2 offsets and the scalar literal 0 for center samples.
            shader.append("#define ").append(name).append("_texOff(p) read_").append(name).append("(vec2(p))\n");
        }
    }
}
