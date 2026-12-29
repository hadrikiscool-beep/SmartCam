// Shrinks the picture and keeps only what is bright enough to spill light.
precision highp float;
in vec2 vUv;
out vec4 color;
uniform SOURCE uSource;
uniform mat4 uTransform;
uniform vec2 uCell;

void main() {
    vec3 sum = vec3(0.0);
    for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
        vec2 uv = vUv + (vec2(x, y) - 1.5) / 4.0 * uCell;
        vec3 c = texture(uSource, (uTransform * vec4(uv, 0.0, 1.0)).xy).rgb;
        sum += c * clamp((max(c.r, max(c.g, c.b)) - 0.62) / 0.38, 0.0, 1.0);
    }
    color = vec4(sum / 16.0, 1.0);
}
