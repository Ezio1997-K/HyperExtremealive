uniform mat4 u_Matrix;
uniform float u_Time;
uniform float u_PlusAlpha;
uniform float u_ParticleAlpha;
uniform float u_ParticleDistance;

attribute vec3 a_Position;
attribute vec4 a_Color;
attribute float a_Size;
attribute float a_HideOnHome;

varying vec4 v_Color;
varying float v_Sparkle;

void main()
{
    vec4 tempPosition = u_Matrix * vec4(a_Position, 1.0);
    gl_Position = tempPosition;

    float resScale = max(0.75, u_ParticleDistance);
    float depthFactor = clamp(1.0 - (tempPosition.z - 1.2) * 0.17, 0.38, 1.25);
    gl_PointSize = clamp(4.8 * depthFactor * a_Size * resScale, 2.2 * resScale, 14.5 * resScale);

    float alpha = clamp((5.2 - tempPosition.z) * 0.48, 0.22, 1.0);
    if (a_HideOnHome < 2.0) {
        alpha = alpha * u_PlusAlpha;
    }

    // 仅中/主亮星随现有 rotation 产生克制微闪，静止时不额外耗电
    float phase = fract(sin(dot(a_Position.xy, vec2(12.9898, 78.233))) * 43758.5453) * 6.28318;
    float twinkleWeight = smoothstep(0.88, 1.65, a_Size);
    float twinkle = mix(1.0, 0.86 + 0.22 * (0.5 + 0.5 * sin(u_Time * 3.0 + phase)), twinkleWeight);

    v_Sparkle = smoothstep(1.55, 2.0, a_Size);
    v_Color = vec4(a_Color.rgb, clamp(a_Color.a * alpha * u_ParticleAlpha * twinkle, 0.0, 1.0));
}
