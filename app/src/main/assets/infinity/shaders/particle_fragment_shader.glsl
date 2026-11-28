precision mediump float;
varying vec4 v_Color;
varying float v_Sparkle;

void main()
{
    vec2 p = gl_PointCoord - vec2(0.5);
    float r2 = dot(p, p);
    if (r2 > 0.25) discard;
    float r = sqrt(r2);

    // 柔和径向高斯亮核 + 外层光晕，替代硬切白点
    float core = exp(-r2 * 26.0);
    float halo = 1.0 - smoothstep(0.0, 0.5, r);
    halo = halo * halo * 0.36;

    // 仅约 4% 主亮星叠加克制的淡淡十字星芒
    float rays = 0.0;
    if (v_Sparkle > 0.01) {
        float ax = abs(p.x);
        float ay = abs(p.y);
        float hRay = exp(-ay * 34.0) * exp(-ax * 7.5);
        float vRay = exp(-ax * 34.0) * exp(-ay * 7.5);
        rays = (hRay + vRay) * 0.30 * v_Sparkle * (1.0 - smoothstep(0.08, 0.5, r));
    }

    float intensity = clamp(core + halo + rays, 0.0, 1.0);
    vec3 col = mix(v_Color.rgb, vec3(1.0), core * 0.55);
    gl_FragColor = vec4(col, v_Color.a * intensity);
}
