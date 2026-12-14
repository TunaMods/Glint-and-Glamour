#version 150

#moj_import <fog.glsl>

// The chromatic slick drawn straight onto a surface (see chromatic_direct.vsh). The slick is chromatic.fsh's, field
// for field: everything from hash to cgChroma is that file's and has to stay in step with it, so a surface looks
// the same drawn here or through the bake. A core shader can't import from a mod's namespace, hence the copy. What
// follows the slick is glint.fsh's fade, which the bake leaves to the glint program that samples it.
//
// The bake's per-config values arrive as uniforms here, set per draw by the RenderType's texture shard:
//   ChromaSeed   = seed offset
//   ChromaFlow   = field-1 flow (xy), field-2 flow (zw), both wrapped to their lattice period on the CPU
//   ChromaParams = colour count (0 is the rainbow fallback; 1..8 are palette texels), hue phase

uniform sampler2D Sampler1; // palette strip: 1px tall, one texel per colour

uniform float FogStart;
uniform float FogEnd;
uniform float GlintAlpha;
uniform vec2 ChromaSeed;
uniform vec4 ChromaFlow;
uniform vec2 ChromaParams;

in float vertexDistance;
in vec2 noiseCoord;

out vec4 fragColor;

const float DENSITY = 7.0;

float hash(vec2 p) {
    p = fract(p * vec2(127.31, 311.7));
    p += dot(p, p + 41.27);
    return fract(p.x * p.y);
}

float vnoise(vec2 p, float per) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash(mod(i, per));
    float b = hash(mod(i + vec2(1.0, 0.0), per));
    float c = hash(mod(i + vec2(0.0, 1.0), per));
    float d = hash(mod(i + vec2(1.0, 1.0), per));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

const vec2 OCT[4] = vec2[4](vec2(0.0, 0.0), vec2(5.2, 1.3), vec2(1.7, 9.2), vec2(8.3, 2.8));

float fbm(vec2 p, float per) {
    float v = 0.0;
    float amp = 0.5;
    float freq = 1.0;
    for (int o = 0; o < 4; o++) {
        v += amp * vnoise(p * freq + OCT[o], per * freq);
        freq *= 2.0;
        amp *= 0.5;
    }
    return v;
}

vec3 hue(float h) {
    vec3 p = abs(fract(vec3(h) + vec3(1.0, 2.0 / 3.0, 1.0 / 3.0)) * 6.0 - 3.0);
    return clamp(p - 1.0, 0.0, 1.0);
}

vec3 cgChroma(int n, float n1, float n2) {
    if (n <= 0) {
        return hue(fract(n1 * 1.6 + n2 * 0.4 + ChromaParams.y));
    }
    float fpos = fract(n1 * 1.3 + n2 * 0.3 + ChromaParams.y) * float(n);
    int i0 = int(floor(fpos)) % n;
    int i1 = (i0 + 1) % n;
    vec3 c0 = texelFetch(Sampler1, ivec2(i0, 0), 0).rgb;
    vec3 c1 = texelFetch(Sampler1, ivec2(i1, 0), 0).rgb;
    return mix(c0, c1, fract(fpos));
}

void main() {
    // The bake is sampled with GL_REPEAT, and its lattice wraps every DENSITY cells, so the unwrapped coordinate
    // gives the field the wrapped one would.
    vec2 uv = noiseCoord * DENSITY;
    int n = int(ChromaParams.x + 0.5);

    float n1 = fbm(uv + ChromaSeed + ChromaFlow.xy, DENSITY);
    float n2 = fbm(uv * 2.0 + ChromaSeed.yx + ChromaFlow.zw, DENSITY * 2.0);

    vec3 col = cgChroma(n, n1, n2);
    float bright = 0.7 + 0.3 * n2;

    float fade = linear_fog_fade(vertexDistance, FogStart, FogEnd) * GlintAlpha;
    fragColor = vec4(col * bright * fade, 1.0);
}
