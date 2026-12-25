#version 120

attribute vec4 at_midBlock; // w: light the block gives off
attribute vec4 mc_Entity;   // x: id of block.properties

varying vec2 texcoord;
varying vec2 lmcoord;
varying vec4 tint;
varying float fogDistance;
varying float glow;
varying float block;
varying vec3 normal;
varying vec3 place; // in the world, for the puddles

uniform mat4 gbufferModelViewInverse;
uniform vec3 cameraPosition;

void main() {
    vec4 view = gl_ModelViewMatrix * gl_Vertex;
    gl_Position = gl_ProjectionMatrix * view;
    texcoord = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy;
    lmcoord = (gl_TextureMatrix[1] * gl_MultiTexCoord1).xy;
    tint = gl_Color;
    fogDistance = length(view.xyz);
    glow = at_midBlock.w;
    block = mc_Entity.x;
    place = (gbufferModelViewInverse * view).xyz + cameraPosition;
    normal = mat3(gbufferModelViewInverse) * (gl_NormalMatrix * gl_Normal);
}
