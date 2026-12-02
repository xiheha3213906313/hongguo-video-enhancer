#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
uniform samplerExternalOES picture;
uniform mat4 transform;
uniform vec2 stepUv;
in vec2 uv;
out vec4 color;
vec3 sampleAt(vec2 p) {
    return texture(picture, (transform * vec4(clamp(p, 0.0, 1.0), 0.0, 1.0)).xy).rgb;
}
void main() {
    if (stepUv.x == 0.0 && stepUv.y == 0.0) {
        color = vec4(sampleAt(uv), 1.0);
        return;
    }
    vec3 sum = vec3(0.0);
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            sum += sampleAt(uv + vec2(float(x), float(y)) * stepUv);
        }
    }
    color = vec4(sum / 9.0, 1.0);
}
