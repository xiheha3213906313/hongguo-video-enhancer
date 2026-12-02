#version 300 es
precision highp float;
precision highp int;
uniform highp sampler2D features;
uniform highp sampler2D weights;
uniform ivec2 tileSize;
uniform int inputColumns;
uniform int outputColumns;
uniform int outputGroups;
out vec4 color;

void main() {
    ivec2 position = ivec2(gl_FragCoord.xy);
    ivec2 tile = position / tileSize;
    int group = tile.y * outputColumns + tile.x;
    if (group >= outputGroups) {
        color = vec4(0.0);
        return;
    }
    ivec2 center = position % tileSize;
    const int lastWeight = KERNEL * KERNEL * CHANNELS;
    vec4 sum = texelFetch(weights, ivec2(lastWeight, group), 0);
    for (int row = 0; row < KERNEL; ++row) {
        for (int col = 0; col < KERNEL; ++col) {
            // TensorFlow kernel rows are top-down. OpenGL texel rows are bottom-up.
            ivec2 samplePos = center + ivec2(col - KERNEL / 2, KERNEL / 2 - row);
            if (any(lessThan(samplePos, ivec2(0))) || any(greaterThanEqual(samplePos, tileSize))) continue;
            int index = (row * KERNEL + col) * CHANNELS;
#if CHANNELS == 1
            float luma = dot(texelFetch(features, samplePos, 0).rgb, vec3(0.299, 0.587, 0.114));
            sum += luma * texelFetch(weights, ivec2(index, group), 0);
#else
            for (int channel = 0; channel < CHANNELS; channel += 4) {
                int inputGroup = channel / 4;
                ivec2 inputTile = ivec2(inputGroup % inputColumns, inputGroup / inputColumns);
                vec4 value = texelFetch(features, samplePos + inputTile * tileSize, 0);
                for (int component = 0; component < min(4, CHANNELS - channel); ++component) {
                    sum += value[component] * texelFetch(weights, ivec2(index + channel + component, group), 0);
                }
            }
#endif
        }
    }
    vec4 slope = texelFetch(weights, ivec2(lastWeight + 1, group), 0);
    color = max(sum, 0.0) + slope * min(sum, 0.0);
}
