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

void direction(inout vec2 dir, inout float len, float w,
               float a, float b, float c, float d, float e) {
    vec2 gradient = vec2(d - b, e - a);
    vec2 span = max(abs(vec2(d, e) - c), abs(c - vec2(b, a)));
    vec2 strength = clamp(abs(gradient) / max(span, vec2(1e-6)), 0.0, 1.0);
    dir += gradient * w;
    len += dot(strength, strength) * w;
}

void accumulate(inout vec3 sum, inout float weight, vec2 offset,
                vec2 dir, vec2 shape, float lobe, float clip, vec3 c) {
    vec2 p = vec2(dot(offset, dir), dot(offset, vec2(-dir.y, dir.x))) * shape;
    float distance2 = min(dot(p, p), clip);
    float base = 0.4 * distance2 - 1.0;
    float window = lobe * distance2 - 1.0;
    float w = (1.5625 * base * base - 0.5625) * window * window;
    sum += c * w;
    weight += w;
}

void main() {
    vec2 source = uv * vec2(textureSize(picture, 0)) - 0.5;
    ivec2 p = ivec2(floor(source));
    vec2 f = fract(source);
    vec3 b = tap(p + ivec2(0,-1));
    vec3 c = tap(p + ivec2(1,-1));
    vec3 e = tap(p + ivec2(-1,0));
    vec3 g = tap(p + ivec2(0,0));
    vec3 h = tap(p + ivec2(1,0));
    vec3 i = tap(p + ivec2(2,0));
    vec3 j = tap(p + ivec2(-1,1));
    vec3 k = tap(p + ivec2(0,1));
    vec3 l = tap(p + ivec2(1,1));
    vec3 m = tap(p + ivec2(2,1));
    vec3 n = tap(p + ivec2(0,2));
    vec3 o = tap(p + ivec2(1,2));
    vec2 dir = vec2(0.0);
    float len = 0.0;
    direction(dir, len, (1.0-f.x)*(1.0-f.y), luma(b),luma(e),luma(g),luma(h),luma(k));
    direction(dir, len, f.x*(1.0-f.y), luma(c),luma(g),luma(h),luma(i),luma(l));
    direction(dir, len, (1.0-f.x)*f.y, luma(g),luma(j),luma(k),luma(l),luma(n));
    direction(dir, len, f.x*f.y, luma(h),luma(k),luma(l),luma(m),luma(o));
    dir = dot(dir, dir) < 1.0/32768.0 ? vec2(1.0, 0.0) : normalize(dir);
    len = 0.25 * len * len;
    float stretch = 1.0 / max(abs(dir.x), abs(dir.y));
    vec2 shape = vec2(1.0 + (stretch - 1.0) * len, 1.0 - 0.5 * len);
    float lobe = 0.5 - 0.29 * len;
    float clip = 1.0 / lobe;
    vec3 sum = vec3(0.0);
    float w = 0.0;
    accumulate(sum,w,vec2(0,-1)-f,dir,shape,lobe,clip,b);
    accumulate(sum,w,vec2(1,-1)-f,dir,shape,lobe,clip,c);
    accumulate(sum,w,vec2(-1,0)-f,dir,shape,lobe,clip,e);
    accumulate(sum,w,vec2(0,0)-f,dir,shape,lobe,clip,g);
    accumulate(sum,w,vec2(1,0)-f,dir,shape,lobe,clip,h);
    accumulate(sum,w,vec2(2,0)-f,dir,shape,lobe,clip,i);
    accumulate(sum,w,vec2(-1,1)-f,dir,shape,lobe,clip,j);
    accumulate(sum,w,vec2(0,1)-f,dir,shape,lobe,clip,k);
    accumulate(sum,w,vec2(1,1)-f,dir,shape,lobe,clip,l);
    accumulate(sum,w,vec2(2,1)-f,dir,shape,lobe,clip,m);
    accumulate(sum,w,vec2(0,2)-f,dir,shape,lobe,clip,n);
    accumulate(sum,w,vec2(1,2)-f,dir,shape,lobe,clip,o);
    vec3 minimum = min(min(g,h), min(k,l));
    vec3 maximum = max(max(g,h), max(k,l));
    color = vec4(clamp(sum / max(w, 1e-6), minimum, maximum), 1.0);
}
