#version 330
#extension GL_ARB_separate_shader_objects : require

#include <minecraft:fog.glsl>
#include <minecraft:dynamictransforms.glsl>
#include <minecraft:projection.glsl>

// glint_color.vsh for glint_multi, plus the per-layer payload GlintPipelines.multiMatrix packs into the
// TextureMat column the UV transform never reads (UV's z is 0): the UV step between neighboring colors and the
// color count. Keep the shared part identical to glint_color.vsh.

layout(location = 0) in vec3 Position;
layout(location = 1) in vec2 UV0;
layout(location = 2) in vec4 Color;

layout(location = 0) out float sphericalVertexDistance;
layout(location = 1) out float cylindricalVertexDistance;
layout(location = 2) out vec2 texCoord0;
layout(location = 3) out vec2 phaseStep;
layout(location = 4) out float colorCount;
#if defined(TRIM_INSIDE) || defined(TRIM_OUTSIDE)
// The piece's trim slot on its trim texture, at this vertex: rows 2 and 3 of TextureMat's first two columns
// hold the slot's corners (u0, v0) and (u1, v1), as the trim's own draw maps the model UV into it.
layout(location = 5) out vec2 trimCoord;
#endif

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    sphericalVertexDistance = fog_spherical_distance(Position);
    cylindricalVertexDistance = fog_cylindrical_distance(Position);
    texCoord0 = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
    phaseStep = TextureMat[2].xy;
    colorCount = TextureMat[2][3];
#if defined(TRIM_INSIDE) || defined(TRIM_OUTSIDE)
    trimCoord = vec2(mix(TextureMat[0][2], TextureMat[1][2], UV0.x), mix(TextureMat[0][3], TextureMat[1][3], UV0.y));
#endif
}
