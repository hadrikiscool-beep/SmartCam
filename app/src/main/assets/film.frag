// Develops the viewfinder picture as Darkroom.kt develops a saved one. Keep the two in step.
precision highp float;
precision highp sampler3D;
in vec2 vUv;
out vec4 color;
uniform SOURCE uSource;
uniform mat4 uTransform;
uniform sampler2D uGlowMap;
uniform sampler3D uLut;
uniform vec3 uGlow;
uniform float uGrain;
uniform float uFringe;
uniform vec2 uSize;
uniform int uSeed;

vec3 source(vec2 uv) { return texture(uSource, (uTransform * vec4(uv, 0.0, 1.0)).xy).rgb; }

float hash(ivec2 p) {
    uint h = uint(p.x) * 374761393u + uint(p.y) * 668265263u + uint(uSeed) * 1274126177u;
    h = (h ^ (h >> 13)) * 1274126177u;
    return float((h ^ (h >> 16)) & 0xFFFFu) / 65535.0;
}

float noise(vec2 p) {
    ivec2 i = ivec2(p);
    vec2 f = p - vec2(i);
    return mix(mix(hash(i), hash(i + ivec2(1, 0)), f.x), mix(hash(i + ivec2(0, 1)), hash(i + ivec2(1, 1)), f.x), f.y) - 0.5;
}

void main() {
    vec3 c = source(vUv);
    if (uFringe > 0.0) {
        vec2 d = (vUv - 0.5) * uFringe;
        c.r = source(vUv + d).r;
        c.b = source(vUv - d).b;
    }
    c = 1.0 - (1.0 - c) * (1.0 - texture(uGlowMap, vUv).rgb * uGlow);
    c = texture(uLut, (clamp(c, 0.0, 1.0) * 32.0 + 0.5) / 33.0).rgb;
    if (uGrain > 0.0) {
        float l = dot(c, vec3(0.299, 0.587, 0.114));
        float n = noise(vUv * uSize * 1100.0 / max(uSize.x, uSize.y));
        c += n * uGrain * (0.35 + 2.6 * l * (1.0 - l));
    }
    color = vec4(c, 1.0);
}
