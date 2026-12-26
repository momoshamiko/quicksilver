#version 330
#extension GL_ARB_separate_shader_objects : require

// The far terrain draws through the shader pack's dh_terrain and dh_water programs. The game compiles this pipeline only
// for its name, its vertex layout and its state. A draw that reaches this shader is outside the clip volume (w < 0).
layout(location = 0) in uvec3 vPosition;

void main() {
    gl_Position = vec4(vec3(vPosition), -1.0);
}
