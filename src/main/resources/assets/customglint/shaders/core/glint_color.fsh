#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:globals.glsl>
#include <minecraft:dynamictransforms.glsl>

// Custom Glints colored glint fragment shader. Vanilla core/glint.fsh multiplies the (grayscale)
// design texture by the global ColorModulator; here the layer color rides the per-vertex Color
// instead, so several colors batch in one draw. ColorModulator stays white but is kept in the
// product so vanilla tint paths still compose.

uniform sampler2D Sampler0;

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
layout(location = 2) in vec2 texCoord0;
layout(location = 3) in vec4 vertexColor;
#ifdef MULTI
uniform sampler2D Sampler1; // the layer's palette: one texel per color, alpha kept
layout(location = 4) flat in vec2 phaseStep;
#endif
#if defined(TRIM_INSIDE) || defined(TRIM_OUTSIDE)
uniform sampler2D TrimSampler; // the piece's trim texture
layout(location = 5) in vec2 trimCoord;
#endif

layout(location = 0) out vec4 fragColor;

void main() {
    // Trim mask: the same 0.1 alpha cutout the trim itself is drawn with. INSIDE keeps the trim's texels only,
    // OUTSIDE drops them, so a piece's glint and its trim's glint never land on the same texel.
#ifdef TRIM_INSIDE
    if (texture(TrimSampler, trimCoord).a < 0.1) {
        discard;
    }
#endif
#ifdef TRIM_OUTSIDE
    if (texture(TrimSampler, trimCoord).a >= 0.1) {
        discard;
    }
#endif
#ifdef MULTI
    // Every color of a simultaneous layer in one pass. The per-color passes each add their color squared
    // (the GLINT blend is srccolor, one), so this sums those squares and writes the square root: one blend
    // adds the same, and the target saturates at 1 the same way. The vertex color is not read; the palette
    // carries each color and its alpha.
    float fade = (1.0 - total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd)) * GlintAlpha;
    int n = textureSize(Sampler1, 0).x;
    vec3 sum = vec3(0.0);
    bool drawn = false;
    for (int i = 0; i < n; i++) {
        vec4 c = texelFetch(Sampler1, ivec2(i, 0), 0);
        vec4 color = texture(Sampler0, texCoord0 + phaseStep * float(i)) * c * ColorModulator;
        // The same discard a per-color pass makes.
        if (color.a < 0.004) continue;
        vec3 rgb = color.rgb * fade * c.a;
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
