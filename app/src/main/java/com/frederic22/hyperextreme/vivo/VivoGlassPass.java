package com.frederic22.hyperextreme.vivo;

import android.graphics.Bitmap;
import android.opengl.GLES30;
import android.opengl.GLUtils;

/**
 * 独立的 GLES 3.0 程序化玻璃纹理 Pass（直纹 / 曲纹 / 磨砂），专供 `:vivo_wallpaper` 进程使用。
 *
 * 支持两种模式（均完整保存并还原 Vivo GL 状态，零外部贴图资源增量）：
 * 1. [drawStaticPhoto]：直接从静态原图纹理采样，按 `VivoPhotoViewport` 与 `VivoWallpaperZoom`
 *    裁切缩放并叠加玻璃折射（`0` 次 FBO 拷贝）；
 * 2. [drawFromFramebuffer]：先通过 `glCopyTexSubImage2D` 将当前 FBO 0 动态画面拷入可复用纹理，
 *    再折射写回 FBO 0（仅当 `style != 0 && prog > 0.001f` 时懒分配并执行，`style == 0` 零开销）。
 */
final class VivoGlassPass implements AutoCloseable {

    private static final String VERT_SRC =
        "#version 300 es\n"
            + "out vec2 vUv;\n"
            + "void main() {\n"
            + "    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));\n"
            + "    vUv = vec2(p.x, 1.0 - p.y);\n"
            + "    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);\n"
            + "}\n";

    private static final String FRAG_SRC =
        "#version 300 es\n"
            + "precision highp float;\n"
            + "in vec2 vUv;\n"
            + "uniform sampler2D uTex;\n"
            + "uniform vec2 uResolution;\n"
            + "uniform vec4 uCrop;\n"
            + "uniform float uZoomScale;\n"
            + "uniform float uFlipSampleY;\n"
            + "uniform float uStyle;\n"
            + "uniform float uProg;\n"
            + "uniform vec2 uMaskOffset;\n"
            + "out vec4 outColor;\n"
            + "\n"
            + "float texHash21(vec2 p) {\n"
            + "    vec2 q = fract(p * vec2(0.1031, 0.1030));\n"
            + "    q += dot(q, q.yx + 33.33);\n"
            + "    return fract((q.x + q.y) * q.x);\n"
            + "}\n"
            + "\n"
            + "float texSmoothNoise(vec2 p) {\n"
            + "    vec2 cell = floor(p);\n"
            + "    vec2 f = fract(p);\n"
            + "    vec2 u = f * f * (3.0 - 2.0 * f);\n"
            + "    float n00 = texHash21(cell);\n"
            + "    float n10 = texHash21(cell + vec2(1.0, 0.0));\n"
            + "    float n01 = texHash21(cell + vec2(0.0, 1.0));\n"
            + "    float n11 = texHash21(cell + vec2(1.0, 1.0));\n"
            + "    return mix(mix(n00, n10, u.x), mix(n01, n11, u.x), u.y);\n"
            + "}\n"
            + "\n"
            + "float texFbm3(vec2 p) {\n"
            + "    float v = 0.0;\n"
            + "    float amp = 0.55;\n"
            + "    v += amp * texSmoothNoise(p); p *= 2.03; amp *= 0.5;\n"
            + "    v += amp * texSmoothNoise(p); p *= 2.03; amp *= 0.5;\n"
            + "    v += amp * texSmoothNoise(p);\n"
            + "    return clamp(v / 0.9625, 0.0, 1.0);\n"
            + "}\n"
            + "\n"
            + "vec3 sampleSource(vec2 suv) {\n"
            + "    vec2 c = clamp(suv, vec2(0.0), vec2(1.0));\n"
            + "    if (uFlipSampleY > 0.5) {\n"
            + "        return texture(uTex, vec2(c.x, 1.0 - c.y)).rgb;\n"
            + "    }\n"
            + "    vec2 z = vec2(0.5, 0.4) + (c - vec2(0.5, 0.4)) / max(uZoomScale, 0.001);\n"
            + "    vec2 t = clamp(uCrop.xy + z * uCrop.zw, vec2(0.0), vec2(1.0));\n"
            + "    return texture(uTex, t).rgb;\n"
            + "}\n"
            + "\n"
            + "vec3 softBlur5(vec2 uv, vec2 rad) {\n"
            + "    vec3 acc = sampleSource(uv) * 0.44;\n"
            + "    acc += sampleSource(uv + vec2( rad.x,  rad.y * 0.45)) * 0.14;\n"
            + "    acc += sampleSource(uv + vec2(-rad.x, -rad.y * 0.45)) * 0.14;\n"
            + "    acc += sampleSource(uv + vec2(-rad.x * 0.45,  rad.y)) * 0.14;\n"
            + "    acc += sampleSource(uv + vec2( rad.x * 0.45, -rad.y)) * 0.14;\n"
            + "    return acc;\n"
            + "}\n"
            + "\n"
            + "void main() {\n"
            + "    vec2 uv = vUv;\n"
            + "    float p = clamp(uProg, 0.0, 1.0);\n"
            + "    if (uStyle < 0.5 || p <= 0.001) {\n"
            + "        outColor = vec4(sampleSource(uv), 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    vec2 sz = max(uResolution, vec2(1.0));\n"
            + "    float minDim = min(sz.x, sz.y);\n"
            + "    if (uStyle < 2.5) {\n"
            + "        bool curved = uStyle > 1.5;\n"
            + "        float wave = curved ? (0.045 * sin(uv.y * 37.7)) : 0.0;\n"
            + "        float ribWidth = curved ? 0.050 : 0.040;\n"
            + "        float localX = fract(((uv.x - 0.5) - wave) / ribWidth + 0.5);\n"
            + "        float lensCurve = localX * localX * localX;\n"
            + "        float focus = curved ? 0.5 : 0.7;\n"
            + "        float distF = abs(lensCurve - focus);\n"
            + "        float g = (lensCurve < focus) ? (distF / focus) : (distF / (1.0 - focus));\n"
            + "        float refractDir = (1.0 - sqrt(clamp(g, 0.0, 1.0))) * 2.0 - 1.0;\n"
            + "        float ampX = 0.030 * p;\n"
            + "        float ampY = curved ? (-0.007 * p) : 0.0;\n"
            + "        vec2 ruv = clamp(uv + vec2(refractDir * ampX, refractDir * ampY), vec2(0.0), vec2(1.0));\n"
            + "        float blurPx = max(2.2 * (minDim / 1080.0), 0.75) * p;\n"
            + "        vec2 blurRad = vec2(blurPx / sz.x, blurPx / sz.y);\n"
            + "        outColor = vec4(clamp(softBlur5(ruv, blurRad), vec3(0.0), vec3(1.0)), 1.0);\n"
            + "        return;\n"
            + "    }\n"
            + "    float cloud = texFbm3(uv * vec2(2.6, 4.6) + uMaskOffset);\n"
            + "    float thr = mix(1.08, -0.08, p);\n"
            + "    float reveal = smoothstep(thr - 0.08, thr + 0.08, cloud);\n"
            + "    float cellPx = max(2.6 * (minDim / 1080.0), 1.35);\n"
            + "    vec2 pxCoord = uv * sz;\n"
            + "    vec2 np = pxCoord / cellPx;\n"
            + "    float stepCell = 1.0 / cellPx;\n"
            + "    float h0 = texSmoothNoise(np);\n"
            + "    float hx = texSmoothNoise(np - vec2(stepCell, 0.0));\n"
            + "    float hy = texSmoothNoise(np - vec2(0.0, stepCell));\n"
            + "    vec2 grad = vec2(hx - h0, hy - h0);\n"
            + "    vec2 ruv = clamp(uv + grad * (0.095 * reveal), vec2(0.0), vec2(1.0));\n"
            + "    float blurPx = max(2.4 * (minDim / 1080.0), 0.9) * p * reveal;\n"
            + "    vec2 blurRad = vec2(blurPx / sz.x, blurPx / sz.y);\n"
            + "    outColor = vec4(clamp(softBlur5(ruv, blurRad), vec3(0.0), vec3(1.0)), 1.0);\n"
            + "}\n";

    private static final int[] CAPS = {
        GLES30.GL_BLEND,
        GLES30.GL_DEPTH_TEST,
        GLES30.GL_STENCIL_TEST,
        GLES30.GL_SCISSOR_TEST,
        GLES30.GL_CULL_FACE
    };
    private static final int[] STATES = {
        GLES30.GL_CURRENT_PROGRAM,
        GLES30.GL_VERTEX_ARRAY_BINDING,
        GLES30.GL_DRAW_FRAMEBUFFER_BINDING,
        GLES30.GL_READ_FRAMEBUFFER_BINDING,
        GLES30.GL_ACTIVE_TEXTURE
    };

    private int program;
    private int vao;
    private int uTex;
    private int uResolution;
    private int uCrop;
    private int uZoomScale;
    private int uFlipSampleY;
    private int uStyle;
    private int uProg;
    private int uMaskOffset;

    private int photoTex;
    private int screenCopyTex;
    private int copyW;
    private int copyH;

    private final int[] state = new int[STATES.length + 1];
    private final int[] viewport = new int[4];
    private final boolean[] colorMask = new boolean[4];
    private final boolean[] enabled = new boolean[CAPS.length];

    private static int compileShader(int type, String source) {
        int s = GLES30.glCreateShader(type);
        GLES30.glShaderSource(s, source);
        GLES30.glCompileShader(s);
        int[] ok = {0};
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            String msg = GLES30.glGetShaderInfoLog(s);
            GLES30.glDeleteShader(s);
            throw new IllegalStateException("VivoGlassPass shader compile failed: " + msg);
        }
        return s;
    }

    private void ensureProgram() {
        if (program != 0) return;
        int v = compileShader(GLES30.GL_VERTEX_SHADER, VERT_SRC);
        int f = 0;
        try {
            f = compileShader(GLES30.GL_FRAGMENT_SHADER, FRAG_SRC);
            program = GLES30.glCreateProgram();
            GLES30.glAttachShader(program, v);
            GLES30.glAttachShader(program, f);
            GLES30.glLinkProgram(program);
            int[] ok = {0};
            GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, ok, 0);
            if (ok[0] == 0) {
                throw new IllegalStateException("VivoGlassPass link failed: " + GLES30.glGetProgramInfoLog(program));
            }
            uTex = GLES30.glGetUniformLocation(program, "uTex");
            uResolution = GLES30.glGetUniformLocation(program, "uResolution");
            uCrop = GLES30.glGetUniformLocation(program, "uCrop");
            uZoomScale = GLES30.glGetUniformLocation(program, "uZoomScale");
            uFlipSampleY = GLES30.glGetUniformLocation(program, "uFlipSampleY");
            uStyle = GLES30.glGetUniformLocation(program, "uStyle");
            uProg = GLES30.glGetUniformLocation(program, "uProg");
            uMaskOffset = GLES30.glGetUniformLocation(program, "uMaskOffset");
            GLES30.glGenVertexArrays(1, ok, 0);
            vao = ok[0];
        } catch (RuntimeException e) {
            if (program != 0) {
                GLES30.glDeleteProgram(program);
                program = 0;
            }
            if (vao != 0) {
                GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0);
                vao = 0;
            }
            throw e;
        } finally {
            GLES30.glDeleteShader(v);
            if (f != 0) GLES30.glDeleteShader(f);
        }
    }

    void uploadPhoto(Bitmap photo, boolean displayP3) {
        if (photo == null || photo.isRecycled()) return;
        int[] prev = {0};
        GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, prev, 0);
        Bitmap upload = VivoColorSpace.convert(photo, displayP3);
        try {
            if (photoTex == 0) {
                int[] ids = {0};
                GLES30.glGenTextures(1, ids, 0);
                photoTex = ids[0];
            }
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTex);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, upload, 0);
        } finally {
            if (upload != photo) upload.recycle();
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, prev[0]);
        }
    }

    boolean hasPhotoTexture() {
        return photoTex != 0;
    }

    private void ensureScreenCopyTexture(int width, int height) {
        if (screenCopyTex != 0 && copyW == width && copyH == height) return;
        if (screenCopyTex == 0) {
            int[] ids = {0};
            GLES30.glGenTextures(1, ids, 0);
            screenCopyTex = ids[0];
        }
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, screenCopyTex);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D,
            0,
            GLES30.GL_RGBA8,
            width,
            height,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_UNSIGNED_BYTE,
            null
        );
        copyW = width;
        copyH = height;
    }

    void drawStaticPhoto(
        VivoPhotoViewport crop,
        float scale,
        int width,
        int height,
        int style,
        float prog,
        float maskOffX,
        float maskOffY
    ) {
        if (photoTex == 0 || crop == null || width <= 0 || height <= 0) return;
        ensureProgram();
        saveState();
        try {
            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0);
            GLES30.glViewport(0, 0, width, height);
            GLES30.glColorMask(true, true, true, true);
            GLES30.glUseProgram(program);
            GLES30.glBindVertexArray(vao);
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, photoTex);
            GLES30.glUniform1i(uTex, 0);
            GLES30.glUniform2f(uResolution, (float) width, (float) height);
            GLES30.glUniform4f(uCrop, crop.left(), crop.top(), crop.width(), crop.height());
            GLES30.glUniform1f(uZoomScale, scale);
            GLES30.glUniform1f(uFlipSampleY, 0f);
            GLES30.glUniform1f(uStyle, (float) style);
            GLES30.glUniform1f(uProg, prog);
            GLES30.glUniform2f(uMaskOffset, maskOffX, maskOffY);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        } finally {
            restoreState();
        }
    }

    void drawFromFramebuffer(
        int width,
        int height,
        int style,
        float prog,
        float maskOffX,
        float maskOffY
    ) {
        if (style <= VivoFlashSpec.TEX_STYLE_NONE || prog <= 0.001f || width <= 0 || height <= 0) {
            return;
        }
        ensureProgram();
        saveState();
        try {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
            ensureScreenCopyTexture(width, height);
            GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0);
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, screenCopyTex);
            GLES30.glCopyTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, 0, 0, width, height);

            GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, 0);
            GLES30.glViewport(0, 0, width, height);
            GLES30.glColorMask(true, true, true, true);
            GLES30.glUseProgram(program);
            GLES30.glBindVertexArray(vao);
            GLES30.glUniform1i(uTex, 0);
            GLES30.glUniform2f(uResolution, (float) width, (float) height);
            GLES30.glUniform4f(uCrop, 0f, 0f, 1f, 1f);
            GLES30.glUniform1f(uZoomScale, 1f);
            GLES30.glUniform1f(uFlipSampleY, 1f);
            GLES30.glUniform1f(uStyle, (float) style);
            GLES30.glUniform1f(uProg, prog);
            GLES30.glUniform2f(uMaskOffset, maskOffX, maskOffY);
            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3);
        } finally {
            restoreState();
        }
    }

    private void saveState() {
        for (int i = 0; i < STATES.length; i++) {
            GLES30.glGetIntegerv(STATES[i], state, i);
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glGetIntegerv(GLES30.GL_TEXTURE_BINDING_2D, state, STATES.length);
        GLES30.glGetIntegerv(GLES30.GL_VIEWPORT, viewport, 0);
        GLES30.glGetBooleanv(GLES30.GL_COLOR_WRITEMASK, colorMask, 0);
        for (int i = 0; i < CAPS.length; i++) {
            enabled[i] = GLES30.glIsEnabled(CAPS[i]);
            GLES30.glDisable(CAPS[i]);
        }
    }

    private void restoreState() {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0);
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, state[STATES.length]);
        GLES30.glActiveTexture(state[4]);
        GLES30.glUseProgram(state[0]);
        GLES30.glBindVertexArray(state[1]);
        GLES30.glBindFramebuffer(GLES30.GL_DRAW_FRAMEBUFFER, state[2]);
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, state[3]);
        GLES30.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
        GLES30.glColorMask(colorMask[0], colorMask[1], colorMask[2], colorMask[3]);
        for (int i = 0; i < CAPS.length; i++) {
            if (enabled[i]) GLES30.glEnable(CAPS[i]);
            else GLES30.glDisable(CAPS[i]);
        }
    }

    @Override
    public void close() {
        if (program != 0) {
            GLES30.glDeleteProgram(program);
            program = 0;
        }
        if (vao != 0) {
            GLES30.glDeleteVertexArrays(1, new int[]{vao}, 0);
            vao = 0;
        }
        if (photoTex != 0) {
            GLES30.glDeleteTextures(1, new int[]{photoTex}, 0);
            photoTex = 0;
        }
        if (screenCopyTex != 0) {
            GLES30.glDeleteTextures(1, new int[]{screenCopyTex}, 0);
            screenCopyTex = 0;
        }
        copyW = 0;
        copyH = 0;
    }
}
