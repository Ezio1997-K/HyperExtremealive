precision highp float;

uniform float u_Alpha;
uniform float u_PlusAlpha;
varying float v_PointAlpha;
varying float v_PlusAlpha;
varying float v_FadeOutColor;
varying float v_FadeInColor;
varying float v_Sparkle;
varying vec3 v_Tint;

void main()
{
    vec2 p = gl_PointCoord - vec2(0.5);
    float r2 = dot(p, p);
    if (r2 > 0.25) discard;
    float r = sqrt(r2);

    float core = exp(-r2 * 26.0);
    float halo = 1.0 - smoothstep(0.0, 0.5, r);
    halo = halo * halo * 0.36;

    float rays = 0.0;
    if (v_Sparkle > 0.01) {
        float ax = abs(p.x);
        float ay = abs(p.y);
        float hRay = exp(-ay * 34.0) * exp(-ax * 7.5);
        float vRay = exp(-ax * 34.0) * exp(-ay * 7.5);
        rays = (hRay + vRay) * 0.30 * v_Sparkle * (1.0 - smoothstep(0.08, 0.5, r));
    }

    float intensity = clamp(core + halo + rays, 0.0, 1.0);
    float alpha = u_Alpha * (1.0 - v_PlusAlpha * u_PlusAlpha) * v_PointAlpha * v_FadeOutColor * v_FadeInColor;
    vec3 col = mix(v_Tint, vec3(1.0), core * 0.55);
    gl_FragColor = vec4(col, alpha * intensity);
}
