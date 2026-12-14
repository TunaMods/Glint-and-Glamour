#version 150

#moj_import <fog.glsl>

// Every color of a simultaneous layer in one pass. rendertype_glint.fsh draws one color per pass, each at its own
// phase along the scroll, and the blend (srccolor, one) adds each pass's color squared onto the target. This
// samples every phase and writes the square root of the sum, so one blend adds what the separate passes added,
// and the target saturates at 1 the same way.
//
// GlintColorsA holds colors 0..3 and GlintColorsB 4..7, one per column, premultiplied by alpha as
// CustomGlintRenderer.premultiply packs ColorModulator. GlintPhaseStep is the UV offset between neighboring
// colors, the offset the per-color passes put into their texture matrices.

uniform sampler2D Sampler0;

uniform mat4 GlintColorsA;
uniform mat4 GlintColorsB;
uniform int GlintColorCount;
uniform vec2 GlintPhaseStep;
uniform float FogStart;
uniform float FogEnd;
uniform float GlintAlpha;

in float vertexDistance;
in vec2 texCoord0;

out vec4 fragColor;

void main() {
    float fade = linear_fog_fade(vertexDistance, FogStart, FogEnd) * GlintAlpha;
    vec3 sum = vec3(0.0);
    bool drawn = false;
    for (int i = 0; i < GlintColorCount; i++) {
        vec4 tex = texture(Sampler0, texCoord0 + GlintPhaseStep * float(i));
        // The same discard rendertype_glint.fsh makes per pass: ColorModulator's alpha is 1, so the test is on the
        // texel.
        if (tex.a < 0.1) continue;
        vec3 color = i < 4 ? GlintColorsA[i].rgb : GlintColorsB[i - 4].rgb;
        vec3 c = tex.rgb * color * fade;
        sum += c * c;
        drawn = true;
    }
    if (!drawn) {
        discard;
    }
    fragColor = vec4(sqrt(sum), 1.0);
}
