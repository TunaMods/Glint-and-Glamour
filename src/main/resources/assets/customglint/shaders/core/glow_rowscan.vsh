#version 150

// glow_composite.vsh, for glow_rowscan. A copy rather than a shared program so each core shader owns its stages.
// Keep the two identical. Fullscreen quad: Position.xy arrives in [0,1] and is remapped to NDC, and UV0 passes
// straight through as the screen texCoord.

in vec3 Position;
in vec2 UV0;

out vec2 texCoord;

void main() {
    gl_Position = vec4(Position.xy * 2.0 - 1.0, 0.0, 1.0);
    texCoord = UV0;
}
