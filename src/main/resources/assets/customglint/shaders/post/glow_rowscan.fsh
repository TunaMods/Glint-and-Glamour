#version 330
#extension GL_ARB_separate_shader_objects : require

// Glow-outline row scan, the first half of post/glow_outline_id's early-out. For each mask texel, within
// GLOW_SEARCH texels along its row:
//   red:   the distance to the nearest VISIBLE silhouette texel (alpha 128..255), this texel included
//   green: the distance to the nearest visible texel of ANOTHER object than this texel's own (its id, the low
//          5 bits of the key). The same as red for an empty texel
//   blue:  this texel's own mask alpha, so the composite knows whose answer green is
// Distances are texels / 255, 255 for none in reach. The composite reads one column of these, runs its kernel
// only where a source can be in reach, and skips the kernel texels nearer than the row's distance.
//
// Any visible texel counts here, before the composite's per-category width and ring occlusion tests, so every
// source the composite accepts is one here too, and a pixel this rules out never rings. The mask is sampled
// with the composite's own sampler (NEAREST, clamp), so edge texels repeat the same way in both.

uniform sampler2D MaskSampler;

layout(location = 0) in vec2 texCoord;

layout(location = 0) out vec4 fragColor;

#ifndef GLOW_SEARCH
#define GLOW_SEARCH 7
#endif

int maskAlpha(vec2 uv) {
    return int(texture(MaskSampler, uv).a * 255.0 + 0.5);
}

void main() {
    float texelX = 1.0 / float(textureSize(MaskSampler, 0).x);
    int own = maskAlpha(texCoord);
    int ownId = (own >= 128 ? own - 128 : own) & 31;
    int any = 255;
    int other = 255;
    // Outward from the texel, so the first hit is the nearest. It stops at the first other object: any visible
    // texel has been met by then.
    for (int d = 0; d <= GLOW_SEARCH && other == 255; d++) {
        int v = maskAlpha(texCoord + vec2(float(d) * texelX, 0.0));
        if (v >= 128) {
            any = min(any, d);
            if (((v - 128) & 31) != ownId) other = d;
        }
        if (d > 0) {
            v = maskAlpha(texCoord - vec2(float(d) * texelX, 0.0));
            if (v >= 128) {
                any = min(any, d);
                if (((v - 128) & 31) != ownId) other = d;
            }
        }
    }
    fragColor = vec4(float(any) / 255.0, float(other) / 255.0, float(own) / 255.0, 1.0);
}
