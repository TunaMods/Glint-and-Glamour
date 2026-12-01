#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:globals.glsl>
#include <minecraft:dynamictransforms.glsl>

// Every color of a simultaneous layer in one pass. glint_color.fsh draws one color per pass, each at its own
// phase along the scroll, and the GLINT blend (src color, one) adds each pass's color squared onto the target.
// This samples every phase and writes the square root of the sum, so one blend adds what the separate passes
// added, and the target saturates at 1 the same way.
//
// Sampler1 holds the layer's colors, one texel each with their own alpha (CustomGlintRenderer's glint color
// strip). The vertex color is not read: the strip carries every color.

uniform sampler2D Sampler0; // grayscale glint design
uniform sampler2D Sampler1; // the layer's colors

layout(location = 0) in float sphericalVertexDistance;
layout(location = 1) in float cylindricalVertexDistance;
layout(location = 2) in vec2 texCoord0;
layout(location = 3) in vec2 phaseStep;
layout(location = 4) in float colorCount;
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
    float fade = (1.0 - total_fog_value(sphericalVertexDistance, cylindricalVertexDistance, FogEnvironmentalStart, FogEnvironmentalEnd, FogRenderDistanceStart, FogRenderDistanceEnd)) * GlintAlpha;
    int n = int(colorCount + 0.5);
    vec3 sum = vec3(0.0);
    bool drawn = false;
    for (int i = 0; i < 8; i++) {
        if (i >= n) break;
        vec4 c = texelFetch(Sampler1, ivec2(i, 0), 0);
        vec4 color = texture(Sampler0, texCoord0 + phaseStep * float(i)) * c * ColorModulator;
        // The same discard glint_color.fsh makes per pass.
        if (color.a < 0.004) continue;
        vec3 rgb = color.rgb * fade * c.a;
        sum += rgb * rgb;
        drawn = true;
    }
    if (!drawn) {
        discard;
    }
    fragColor = vec4(sqrt(sum), 1.0);
}
