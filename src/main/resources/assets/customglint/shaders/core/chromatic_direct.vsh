#version 150

#moj_import <fog.glsl>

// The chromatic slick drawn straight onto a surface, where our own program draws: off a shader pack, and in the
// GUI under one. glint.vsh with the texture coordinate handed on as the slick's noise coordinate: TextureMat is the
// same scale matrix the baked slick is sampled through, so one unit of it is one repeat of the bake.

in vec3 Position;
in vec2 UV0;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform mat3 IViewRotMat;
uniform mat4 TextureMat;
uniform int FogShape;

out float vertexDistance;
out vec2 noiseCoord;

void main() {
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);

    vertexDistance = fog_distance(ModelViewMat, IViewRotMat * Position, FogShape);
    noiseCoord = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
}
