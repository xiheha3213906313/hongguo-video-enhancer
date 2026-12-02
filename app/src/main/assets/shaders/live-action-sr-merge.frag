#version 300 es
precision highp float;
precision highp int;

uniform highp sampler2D picture;
uniform highp sampler2DArray residual;
in vec2 uv;
out vec4 color;

void main() {
    ivec2 position = ivec2(gl_FragCoord.xy);
    // PixelShuffle channels encode top-left, top-right, bottom-left, bottom-right.
    int phase = (1 - (position.y & 1)) * 2 + (position.x & 1);
    float correction = texelFetch(residual, ivec3(position / 2, 0), 0)[phase];
    vec3 base = texture(picture, uv).rgb;
    float luma = dot(base, vec3(0.2126, 0.7152, 0.0722));
    float delta = clamp(luma + correction, 0.0, 1.0) - luma;
    color = vec4(clamp(base + delta, 0.0, 1.0), 1.0);
}
