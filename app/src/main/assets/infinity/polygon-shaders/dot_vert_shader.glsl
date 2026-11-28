uniform mat4 uWorldMatrix;
uniform float uPointSizeRatio;
uniform float uNear;
uniform float uGroupAlpha[5];
uniform float uOverBrightness;

attribute vec4 aPosition;
attribute vec4 aColor;
attribute float aGroup;
attribute float aStartTime;
attribute float aEndTime;

varying vec4 vColor;
varying float vSparkle;

void main()
{
    vec4 translatedPos = uWorldMatrix * aPosition;
    gl_Position = translatedPos;

    float distanceAlpha = 0.4;
    float near = uNear;
    if (near < 0.0) near *= -1.0;

    float zPos = translatedPos.z;
    if (zPos < -near) zPos = -near;

    zPos = (near + zPos) / near; // 0 ~ 2 range
    distanceAlpha += zPos * 0.3;
    float pt = clamp(zPos * 2.15 * uPointSizeRatio, 2.8, 10.5);
    gl_PointSize = pt;

    float hash = fract(sin(dot(aPosition.xy, vec2(12.9898, 78.233))) * 43758.5453);
    vSparkle = smoothstep(7.4, 9.8, pt) * step(0.84, hash);

    if (aGroup >= 0.0) {
        float groupAlpha = uGroupAlpha[int(aGroup)];
        float blankingAlpha = 0.0;
        if (aEndTime <= groupAlpha) {
            blankingAlpha = 1.0;
        } else if (aStartTime <= groupAlpha) {
            blankingAlpha = (sin(15.7075 * (groupAlpha - aStartTime) - 1.571) + 1.4) / 2.4;
        }

        vColor = vec4(
            aColor.r + uOverBrightness,
            aColor.g + uOverBrightness,
            aColor.b + uOverBrightness,
            (aColor.a + uOverBrightness) * blankingAlpha * distanceAlpha
        );
    } else {
        vColor = vec4(
            aColor.r + uOverBrightness,
            aColor.g + uOverBrightness,
            aColor.b + uOverBrightness,
            (aColor.a + uOverBrightness) * distanceAlpha
        );
    }
}
