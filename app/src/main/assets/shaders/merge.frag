#version 300 es
precision highp float;
uniform sampler2D picture;
uniform highp sampler2D lumaTexture;
#ifdef FSRCNN_SMALL
uniform int scale;
uniform int columns;
uniform ivec2 tileSize;
#endif
in vec2 uv;
out vec4 color;
void main() {
    vec3 base = texture(picture, uv).rgb;
#ifdef FSRCNN_SMALL
    ivec2 position = ivec2(gl_FragCoord.xy);
    ivec2 phase = position % scale;
    int channel = (scale - 1 - phase.y) * scale + phase.x;
    int group = channel / 4;
    ivec2 tile = ivec2(group % columns, group / columns);
    float luma = clamp(texelFetch(lumaTexture, position / scale + tile * tileSize, 0)[channel % 4], 0.0, 1.0);
    float delta = luma - dot(base, vec3(0.299, 0.587, 0.114));
#else
    float delta = texture(lumaTexture, uv).r - dot(base, vec3(0.2126, 0.7152, 0.0722));
#endif
    color = vec4(clamp(base + delta, 0.0, 1.0), 1.0);
}
