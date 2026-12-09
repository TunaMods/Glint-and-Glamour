#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// Custom Glints colored glint vertex shader. Identical to vanilla core/glint.vsh except it carries
// a per-vertex Color so simultaneous multi-color glint layers can be batched into one draw (the
// 26.1 RenderPipeline model has no per-RenderType ColorModulator hook; color is baked into the
// vertices instead). Animation still rides the TextureMat uniform fed by a per-layer
// TextureTransform supplier (see CustomGlintRenderer.forGlint).

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec2 texCoord0;
layout(location = 3) out vec4 vertexColor;
#ifdef MULTI
// The UV offset between neighboring colors, from TextureMat[2].xy.
layout(location = 4) flat out vec2 phaseStep;
#endif
#if defined(TRIM_INSIDE) || defined(TRIM_OUTSIDE)
// The piece's trim slot on its trim texture, at this vertex: rows 2 and 3 of TextureMat's first two columns
// hold the slot rect (u0, v0) and (u1, v1), as the trim's own draw wraps the model UV into it.
layout(location = 5) out vec2 trimCoord;
#endif

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    texCoord0 = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
    vertexColor = Color;
#ifdef MULTI
    phaseStep = vec2(TextureMat[2][0], TextureMat[2][1]);
#endif
#if defined(TRIM_INSIDE) || defined(TRIM_OUTSIDE)
    trimCoord = vec2(mix(TextureMat[0][2], TextureMat[1][2], UV0.x), mix(TextureMat[0][3], TextureMat[1][3], UV0.y));
#endif
}
