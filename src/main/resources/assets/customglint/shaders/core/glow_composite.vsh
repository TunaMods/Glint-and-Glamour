#version 150

// Fullscreen quad: Position.xy arrives in [0,1] (built by GlowOutlineRenderer's Tesselator quad) and is
// remapped to NDC. UV0 passes straight through as the screen texCoord.
// Neither stage declares ProjMat/ModelViewMat. Positioning needs no transform, and the fsh
// linearises the scene depth from the ProjA/ProjB scalars instead. RingDepth is the NDC z the GUI ring
// depth-tests at (its icon's z), so a stack count drawn in front of the icon stays over it.

in vec3 Position;
in vec2 UV0;

uniform float RingDepth;

out vec2 texCoord;

void main() {
    gl_Position = vec4(Position.xy * 2.0 - 1.0, RingDepth, 1.0);
    texCoord = UV0;
}
