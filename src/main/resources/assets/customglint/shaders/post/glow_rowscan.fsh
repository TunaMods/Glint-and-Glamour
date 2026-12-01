#version 330
#extension GL_ARB_separate_shader_objects : require

// Glow-outline row scan, the first half of post/glow_outline_id's early-out. For each pixel, the horizontal
// distance in texels to the nearest VISIBLE silhouette texel in its own row, of any object, within GLOW_SEARCH,
// written as distance / 255 in red, or 255 when there is none. The composite reads one column of these and
// runs its full kernel only where a source can be in reach.
//
// A source here is any visible mask texel, before the composite's identity, per-category width and ring
// occlusion tests, so every source the composite accepts is one here too, and a pixel this rules out never
// rings. The mask is sampled with the composite's own sampler (NEAREST, clamp), so edge texels repeat the
// same way in both.

uniform sampler2D MaskSampler;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

#ifndef GLOW_SEARCH
#define GLOW_SEARCH 7
#endif

bool isSource(vec2 uv) {
    return int(texture(MaskSampler, uv).a * 255.0 + 0.5) >= 128;
}

void main() {
    float texelX = 1.0 / float(textureSize(MaskSampler, 0).x);
    int best = 255;
    // Outward from the pixel, so the first hit is the nearest and the scan stops there.
    for (int d = 0; d <= GLOW_SEARCH; d++) {
        if (isSource(texCoord + vec2(float(d) * texelX, 0.0)) || (d > 0 && isSource(texCoord - vec2(float(d) * texelX, 0.0)))) {
            best = d;
            break;
        }
    }
    fragColor = vec4(float(best) / 255.0, 0.0, 0.0, 1.0);
}
