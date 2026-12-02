#version 300 es
// Adapted from AMD FidelityFX FSR 1, Copyright (c) 2021 Advanced Micro Devices, Inc.
// SPDX-License-Identifier: MIT. See licenses/AMD-FSR1-MIT.txt.
precision highp float;
precision highp int;
uniform sampler2D picture;
in vec2 uv;
out vec4 color;
vec3 tap(ivec2 p) {
    return texelFetch(picture, clamp(p, ivec2(0), textureSize(picture, 0) - 1), 0).rgb;
}
float luma(vec3 c) { return c.g + 0.5 * (c.r + c.b); }
void main() {
    ivec2 p = ivec2(uv * vec2(textureSize(picture, 0)));
    vec3 b = tap(p + ivec2(0,-1));
    vec3 d = tap(p + ivec2(-1,0));
    vec3 e = tap(p);
    vec3 f = tap(p + ivec2(1,0));
    vec3 h = tap(p + ivec2(0,1));
    vec3 low = min(min(b,d),min(f,h));
    vec3 high = max(max(b,d),max(f,h));
    vec3 hitMin = min(low,e) / max(4.0*high, vec3(1e-6));
    vec3 hitMax = (max(high,e) - 1.0) / max(4.0*(1.0-low), vec3(1e-6));
    vec3 limits = max(-hitMin, hitMax);
    float lobe = clamp(max(limits.r, max(limits.g, limits.b)), -0.1875, 0.0) * 0.48;
    float noise = abs(0.25*luma(b+d+f+h) - luma(e));
    float span = luma(max(high,e)) - luma(min(low,e));
    lobe *= 1.0 - 0.5*clamp(noise/max(span,1e-6),0.0,1.0);
    color = vec4(clamp((e + lobe*(b+d+f+h))/(1.0+4.0*lobe), 0.0, 1.0), 1.0);
}
