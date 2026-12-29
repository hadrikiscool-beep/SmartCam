// One direction of the glow's blur. The weights are Plane3.KERNEL.
precision highp float;
in vec2 vUv;
out vec4 color;
uniform sampler2D uSource;
uniform vec2 uStep;
uniform float uKernel[13];

void main() {
    vec3 sum = texture(uSource, vUv).rgb * uKernel[0];
    for (int i = 1; i < 13; i++) {
        vec2 d = uStep * float(i);
        sum += (texture(uSource, vUv + d).rgb + texture(uSource, vUv - d).rgb) * uKernel[i];
    }
    color = vec4(sum, 1.0);
}
