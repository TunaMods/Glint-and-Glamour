#version 330

// Glow-outline row scan, the first half of glow_outline_id's early-out. For each mask texel, the horizontal
// distance in texels to the nearest VISIBLE silhouette texel (alpha 128..255) in the same row, within
// GLOW_SEARCH, written as distance / 255 in red, or 255 when there is none. The ROW_SCAN composite reads one
// column of these and runs its full kernel only where a source can be in reach.
//
// Any visible texel counts here, before the composite's id, per-category reach and ring-occlusion tests, so
// every source the composite accepts is one here too, and a texel this rules out never rings.

uniform sampler2D MaskSampler;

in vec2 texCoord;

out vec4 fragColor;

#ifndef GLOW_SEARCH
#define GLOW_SEARCH 7
#endif

bool isSource(vec2 uv) {
    return int(texture(MaskSampler, uv).a * 255.0 + 0.5) >= 128;
}

void main() {
    float texelX = 1.0 / float(textureSize(MaskSampler, 0).x);
    int best = 255;
    // Outward from the texel, so the first hit is the nearest and the scan stops there.
    for (int d = 0; d <= GLOW_SEARCH; d++) {
        if (isSource(texCoord + vec2(float(d) * texelX, 0.0))
                || (d > 0 && isSource(texCoord - vec2(float(d) * texelX, 0.0)))) {
            best = d;
            break;
        }
    }
    fragColor = vec4(float(best) / 255.0, 0.0, 0.0, 1.0);
}
