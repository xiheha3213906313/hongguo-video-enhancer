#version 300 es
precision highp float;
uniform sampler2D picture;
uniform vec2 stepUv;
in vec2 uv;
out vec4 color;
void main() {
    if (stepUv.x == 0.0 && stepUv.y == 0.0) {
        color = texture(picture, uv);
        return;
    }
    vec4 sum = vec4(0.0);
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            sum += texture(picture, uv + vec2(float(x), float(y)) * stepUv);
        }
    }
    color = sum / 9.0;
}
