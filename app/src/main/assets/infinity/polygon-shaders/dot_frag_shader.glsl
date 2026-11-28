precision mediump float;
uniform mediump float uGlobalAlpha;

varying mediump vec4 vColor;
varying mediump float vSparkle;

void main()
{
    vec2 p = gl_PointCoord - vec2(0.5);
    float r2 = dot(p, p);
    if (r2 > 0.25) discard;
    float r = sqrt(r2);

    float core = exp(-r2 * 24.0);
    float halo = 1.0 - smoothstep(0.0, 0.5, r);
    halo = halo * halo * 0.42;

    float rays = 0.0;
    if (vSparkle > 0.01) {
        float ax = abs(p.x);
        float ay = abs(p.y);
        float hRay = exp(-ay * 32.0) * exp(-ax * 7.5);
        float vRay = exp(-ax * 32.0) * exp(-ay * 7.5);
        rays = (hRay + vRay) * 0.24 * vSparkle * (1.0 - smoothstep(0.08, 0.5, r));
    }

    float intensity = clamp(core + halo + rays, 0.0, 1.0);
    vec3 col = mix(vColor.rgb, vec3(1.0), core * 0.45);
    gl_FragColor = vec4(col, vColor.a * uGlobalAlpha * intensity);
}
