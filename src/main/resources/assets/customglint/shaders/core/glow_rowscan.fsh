#version 150

// Glow-outline row scan, the first half of the composite's early-out. For each pixel, the horizontal distance
// in texels to the nearest visible silhouette texel of TargetId in the same row, within SearchRadius, written
// as distance / 255 in red, or 255 when there is none. The composite reads one column of these and runs its
// full kernel only where a source can be in reach.
//
// A source here is any visible texel of the target id, before the composite's per-source width, ring occlusion
// and speck guard, so every source the composite accepts is one here too and a pixel this rules out never rings.

uniform sampler2D Sampler0;
uniform int SearchRadius;
uniform int TargetId;

in vec2 texCoord;

out vec4 fragColor;

bool isSource(vec2 uv) {
    int v = int(texture(Sampler0, uv).a * 255.0 + 0.5);
    if (v < 128) return false;
    return TargetId < 0 || ((v - 128) & 31) == TargetId;
}

void main() {
    float texelX = 1.0 / float(textureSize(Sampler0, 0).x);
    int best = 255;
    // Outward from the pixel, so the first hit is the nearest and the scan stops there.
    for (int d = 0; d <= SearchRadius; d++) {
        if (isSource(texCoord + vec2(float(d) * texelX, 0.0)) || (d > 0 && isSource(texCoord - vec2(float(d) * texelX, 0.0)))) {
            best = d;
            break;
        }
    }
    fragColor = vec4(float(best) / 255.0, 0.0, 0.0, 1.0);
}
