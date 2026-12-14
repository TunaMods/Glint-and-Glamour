#version 330

#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:globals.glsl>
#moj_import <minecraft:dynamictransforms.glsl>

// Custom Glints colored glint fragment shader. Vanilla core/glint.fsh multiplies the (grayscale)
// design texture by the global ColorModulator; here the layer color rides the per-vertex Color
// instead, so several colors batch in one draw. ColorModulator stays white but is kept in the
// product so vanilla tint paths still compose. See 26/09-renderer-api-verified.md.

uniform sampler2D Sampler0;

in float sphericalVertexDistance;
in float cylindricalVertexDistance;
in vec2 texCoord0;
in vec4 vertexColor;
#ifdef TRIM_MASK
uniform sampler2D TrimSampler; // the armor trim atlas
in vec2 trimCoord;
#endif
#ifdef MULTI
// The layer's colors, one ARGB texel each, in order.
uniform sampler2D PaletteSampler;
#endif

out vec4 fragColor;

void main() {
#ifdef TRIM_MASK
    // The trim's own cutout (vanilla's armor shaders use 0.1). 1 keeps the glint off the trim, 2 on it.
    bool onTrim = texture(TrimSampler, trimCoord).a >= 0.1;
#if TRIM_MASK == 1
    if (onTrim) discard;
#else
    if (!onTrim) discard;
#endif
#endif
#ifdef MULTI
    // Every color of a simultaneous layer in one pass. Each per-color pass sampled the design at its own phase
    // (color i is shifted i * step along the scroll, step in TextureMat m02/m12) and the GLINT blend added its
    // rgb squared. Summing those squares and writing the square root makes one blend add the same, and the
    // target saturates the same way, since every term is positive.
    float multiFade = (1.0 - total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd)) * GlintAlpha;
    vec2 phaseStep = vec2(TextureMat[0][2], TextureMat[1][2]);
    int count = textureSize(PaletteSampler, 0).x;
    vec3 sum = vec3(0.0);
    bool drawn = false;
    for (int i = 0; i < count; i++) {
        vec4 layerColor = texelFetch(PaletteSampler, ivec2(i, 0), 0);
        vec4 c = texture(Sampler0, texCoord0 + phaseStep * float(i)) * layerColor * ColorModulator;
        if (c.a < 0.004) continue; // the discard each per-color pass made
        vec3 rgb = c.rgb * multiFade * layerColor.a;
        sum += rgb * rgb;
        drawn = true;
    }
    if (!drawn) {
        discard;
    }
    fragColor = vec4(sqrt(sum), 1.0);
#else
    vec4 color = texture(Sampler0, texCoord0) * vertexColor * ColorModulator;
    if (color.a < 0.004) {
        discard;
    }
    float fade = (1.0 - total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd)) * GlintAlpha;
    // The glint blend is additive, so on-screen opacity is the brightness of the emitted rgb. The DESIGN
    // renders at FULL brightness: its texture alpha decides the SHAPE only (the discard above), never the
    // brightness, exactly like vanilla core/glint (color.rgb * fade). Only the colour's OWN alpha
    // (vertexColor.a) scales it, so a deliberately-translucent glint colour still fades.
    // Was `* color.a` (= textureAlpha * vertexColor.a), which folded the design texture's own alpha into
    // brightness and washed out soft-edged / gradient designs (the "too transparent" report).
    fragColor = vec4(color.rgb * fade * vertexColor.a, color.a);
#endif
}
