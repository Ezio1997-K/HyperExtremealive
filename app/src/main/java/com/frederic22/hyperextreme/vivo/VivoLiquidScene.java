package com.frederic22.hyperextreme.vivo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.opengl.EGL14;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * 液态壁纸（NaturalEffects，全量 4 款流体/折射样式 + 4 档折射强度 + 4 档蒙版范围 + 选区轻点交互）
 * 独立 GL 场景控制器，仅运行在 `:vivo_wallpaper` 独立进程的 GL 线程上。
 */
public final class VivoLiquidScene implements VivoScene {
    private static final String TAG = "VIVO_LIQUID";
    private static final String BASE = "com.vivo.livewallpaper.box.personalization.";
    private static final String RENDER_PKG = "com.vivo.livewallpaper.sdk.r2d.render.";

    private final VivoCalls api;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ConcurrentLinkedQueue<Runnable> glTasks = new ConcurrentLinkedQueue<>();
    private final Runnable invalidate;
    private final int width;
    private final int height;
    private final VivoWallpaperZoom zoom = new VivoWallpaperZoom();
    private final VivoWallpaperDim dim = new VivoWallpaperDim();
    private final VivoDimPass dimPass = new VivoDimPass();
    private final VivoGlassPass glassPass = new VivoGlassPass();
    private final VivoGlassState glassState = new VivoGlassState();
    private final VivoPhotoViewport staticCrop = new VivoPhotoViewport();
    private final boolean lockEngine;

    private Object render;
    private Object controller;
    private LiquidTextureLayer layer;
    private Object layerContract;
    private VivoLiquidSensitivity liquidSensitivity;
    private VivoLiquidRegion liquidRegion;
    private VivoLiquidRegionPass regionPass;
    private Bitmap liquidMask;
    private int photoWidth;
    private int photoHeight;

    private VivoServiceTarget target;
    private int mode = 2;
    private volatile boolean mainStopped;
    private volatile boolean closed;
    private volatile boolean visible;
    private volatile boolean musicYielded;
    private volatile float drawnScale = 1f;
    private volatile long touchUntil = 0L;
    private boolean touching;
    private boolean visibilitySet;
    private boolean running;
    private boolean systemFullAodScaling;

    private boolean effectiveWallpaperZoom() {
        return target.getWallpaperZoom() && !systemFullAodScaling;
    }

    public VivoLiquidScene(
        VivoEngineRuntime runtime,
        VivoServiceTarget initialTarget,
        int width,
        int height,
        int initialMode,
        boolean lockEngine,
        Runnable invalidate
    ) throws Exception {
        this.api = new VivoCalls(runtime);
        this.target = initialTarget;
        this.width = width;
        this.height = height;
        this.mode = initialMode;
        this.lockEngine = lockEngine;
        this.invalidate = invalidate;

        long now = System.nanoTime();
        zoom.enabled(initialTarget.getWallpaperZoom(), initialMode, now);
        dim.target(initialTarget.getAodBrightness(), initialMode, false, now);
        glassState.init(initialTarget.getTexStyle(), initialTarget.getTexScope(), initialMode, now, lockEngine);

        Bitmap photo = loadPhoto(runtime, initialTarget.getPhotoPath());
        Bitmap subject = loadMask(runtime, initialTarget.getSubjectPath(), initialTarget.getPhotoPath().isEmpty());
        Bitmap paint = loadCustomMask(initialTarget.getPaintPath());
        try {
            photoWidth = photo.getWidth();
            photoHeight = photo.getHeight();

            Object settings = api.make(RENDER_PKG + "b", new Class<?>[0]);
            api.set(settings, "designWidth", width);
            api.set(settings, "designHeight", height);
            Object environment = api.make("a5.l", new Class<?>[]{Context.class}, runtime);
            render = api.make(
                BASE + "plugin.naturaleffects.NaturalEffectsPreRender",
                new Class<?>[]{api.type(RENDER_PKG + "b"), api.type("a5.l")},
                settings,
                environment
            );
            Class<?> callback = api.type(RENDER_PKG + "f");
            Object hostCallback = Proxy.newProxyInstance(
                callback.getClassLoader(),
                new Class<?>[]{callback},
                (o, m, args) -> {
                    switch (m.getName()) {
                        case "queueEvent":
                            if (!closed) {
                                glTasks.add((Runnable) args[0]);
                                invalidate.run();
                            }
                            return null;
                        case "requestRending":
                        case "resume":
                            if (!closed && visible) invalidate.run();
                            return null;
                        case "hashCode":
                            return System.identityHashCode(o);
                        case "equals":
                            return o == args[0];
                        case "toString":
                            return "HyperExtreme VivoLiquid host";
                        default:
                            return null;
                    }
                }
            );
            api.call(render, "setCallback", new Class<?>[]{callback}, hostCallback);
            api.call(render, "glSurfaceCreate");
            api.call(render, "glSurfaceChange", new Class<?>[]{int.class, int.class}, width, height);

            boolean displayP3 = VivoColorSpace.isDisplayP3(
                EGL14.eglGetCurrentDisplay(),
                EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            );
            api.call(render, "setWideColorGamutEnable", new Class<?>[]{boolean.class}, displayP3);

            VivoPhotoViewport vp = new VivoPhotoViewport();
            vp.restore(initialTarget.getCropX(), initialTarget.getCropY(), initialTarget.getCropZoom());
            staticCrop.dimensions(photo.getWidth(), photo.getHeight(), width, height);
            staticCrop.restore(initialTarget.getCropX(), initialTarget.getCropY(), initialTarget.getCropZoom());
            if (initialTarget.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY) {
                glassPass.uploadPhoto(photo, displayP3);
            }
            boolean backgroundArea = initialTarget.getArea() == VivoLiquidSpec.AREA_BACKGROUND;
            boolean flipY = !uprightLiquid();

            layer = new LiquidTextureLayer(
                api, render, width, height, photo, subject, paint, vp, backgroundArea, flipY, displayP3
            );
            layerContract = layer.proxy;
            Class<?> layerType = api.type("com.android.systemui.plugins.IVAGLayer");

            liquidRegion = new VivoLiquidRegion(
                initialTarget.getArea(),
                initialTarget.getCropX(),
                initialTarget.getCropY(),
                initialTarget.getCropZoom(),
                photo,
                subject,
                paint,
                width,
                height
            );
            regionPass = new VivoLiquidRegionPass(photo, liquidRegion.mask, displayP3);

            Object config = api.make("D3.a", new Class<?>[0]);
            Object customBean = bean(BASE + "plugin.effectscard.EffectsCardCustomDataBean", buildEngineJson(initialTarget));
            api.call(config, "setCustomDataBean", new Class<?>[]{customBean.getClass()}, customBean);
            api.set(config, "a", 1);
            api.set(config, "c", width);
            api.set(config, "d", height);
            api.set(config, "e", true);
            api.set(config, "surfaceType", 2);
            api.set(config, "isPreview", true);

            if (uprightLiquid()) {
                liquidMask = liquidRegion.mask;
                applyLiquidWeights(config, vp);
            }

            controller = api.make(
                BASE + "plugin.naturaleffects.NaturalEffectsPreCtrl",
                new Class<?>[]{render.getClass()},
                render
            );
            api.call(controller, "create", new Class<?>[]{config.getClass(), layerType}, config, layerContract);
            api.call(controller, "onGLSurfaceChanged", new Class<?>[]{int.class, int.class}, width, height);

            Object animation = api.get(api.get(controller, "mStrategy"), "d");
            liquidSensitivity = new VivoLiquidSensitivity(
                api,
                api.get(animation, uprightLiquid() ? "f" : "e"),
                initialTarget.getSensitivity()
            );
            if (!initialTarget.getLiquidAutoMotion()) {
                main.post(() -> {
                    if (!closed) {
                        try {
                            idleLiquid();
                        } catch (Exception e) {
                            Log.w(TAG, "Liquid idle init failed", e);
                        }
                    }
                });
            }
        } catch (Exception e) {
            close();
            throw e;
        } finally {
            photo.recycle();
            if (subject != null) subject.recycle();
            if (paint != null) paint.recycle();
        }
    }

    private boolean uprightLiquid() {
        return target.getStyle() == 1;
    }

    private static String buildEngineJson(VivoServiceTarget t) throws Exception {
        return new JSONObject()
            .put("service", "com.vivo.livewallpaper.box.wallpaper.NaturalEffects")
            .put("effectType", t.getStyle())
            .put("effectArea", t.getArea())
            .put("refractionGear", t.getRefraction())
            .put("patternStyle", VivoFlashSpec.DEFAULT_PATTERN)
            .put("subjectState", true)
            .put("hasDoodled", !t.getPaintPath().isEmpty())
            .toString();
    }

    private static Bitmap loadPhoto(VivoEngineRuntime runtime, String photoPath) throws IOException {
        if (photoPath != null && !photoPath.isEmpty()) {
            File f = new File(photoPath);
            if (f.isFile() && f.length() > 0L) {
                return ImageDecoder.decodeBitmap(ImageDecoder.createSource(f), (decoder, info, s) -> {
                    int maxSide = Math.max(info.getSize().getWidth(), info.getSize().getHeight());
                    if (maxSide > 2560) {
                        float scale = 2560f / maxSide;
                        decoder.setTargetSize(
                            Math.max(1, Math.round(info.getSize().getWidth() * scale)),
                            Math.max(1, Math.round(info.getSize().getHeight() * scale))
                        );
                    }
                    decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                });
            }
        }
        try (InputStream in = runtime.getAssets().open("vivo/default/liquid.jpg")) {
            Bitmap b = BitmapFactory.decodeStream(in);
            if (b == null) throw new IOException("无法解码内置液态壁纸 vivo/default/liquid.jpg");
            return b;
        }
    }

    private static Bitmap loadMask(VivoEngineRuntime runtime, String path, boolean defaultPhoto) {
        Bitmap custom = loadCustomMask(path);
        if (custom != null) return custom;
        if (!defaultPhoto) return null;
        try (InputStream in = runtime.getAssets().open("vivo/default/liquid-mask.png")) {
            return BitmapFactory.decodeStream(in);
        } catch (IOException ignored) {
            return null;
        }
    }

    private static Bitmap loadCustomMask(String path) {
        if (path == null || path.isEmpty()) return null;
        File f = new File(path);
        if (!f.isFile() || f.length() <= 0L) return null;
        return BitmapFactory.decodeFile(f.getAbsolutePath());
    }

    private Object bean(String type, String json) throws Exception {
        Object result = api.type("e3.l").getMethod("a", String.class, Class.class).invoke(null, json, api.type(type));
        if (result == null) throw new IllegalArgumentException("Invalid Vivo bean: " + type);
        return result;
    }

    private void applyLiquidWeights(Object config, VivoPhotoViewport viewport) throws Exception {
        if (liquidMask == null) return;
        VivoPhotoViewport crop = new VivoPhotoViewport();
        crop.dimensions(photoWidth, photoHeight, width, height);
        crop.restore(viewport.centerX(), viewport.centerY(), viewport.zoom());
        int w = liquidMask.getWidth();
        int h = liquidMask.getHeight();
        Rect rect = new Rect(
            Math.round(crop.left() * w),
            Math.round(crop.top() * h),
            Math.round((crop.left() + crop.width()) * w),
            Math.round((crop.top() + crop.height()) * h)
        );
        int columns = width < height ? 20 : Math.round(20f * width / height);
        int rows = width < height ? Math.round(20f * height / width) : 20;
        float[] weights = (float[]) api.type("Q3.c")
            .getMethod("k", Bitmap.class, Rect.class, int.class, int.class)
            .invoke(null, liquidMask, rect, columns, rows);
        api.set(config, "b", weights);
        Object effect = api.make(BASE + "bean.EffectJsonBean", new Class<?>[0]);
        api.set(effect, "maskWeights", weights);
        api.set(config, "effect", effect);
    }

    private void idleLiquid() throws Exception {
        api.call(controller, "stopAnim");
        api.set(controller, "mPreviewMode", true);
        api.call(api.get(controller, "mStrategy"), "f");
    }

    @Override
    public void setVisible(boolean value) {
        if (closed) return;
        boolean wasVisible = visible;
        if (visibilitySet && visible == value) {
            if (value) updateAnimation();
            return;
        }
        visibilitySet = true;
        visible = value;
        if (!value) {
            zoom.pause();
            dim.pause();
            glassState.pauseToTarget();
            touchUntil = 0L;
            touching = false;
        } else if (!wasVisible && !lockEngine && mode == 2) {
            glassState.consumePreArmOnDesktopVisible(System.nanoTime());
        }
        updateAnimation();
        if (value) invalidate.run();
    }

    @Override
    public void setMusicYielded(boolean yielded) {
        if (closed || musicYielded == yielded) return;
        long now = System.nanoTime();
        musicYielded = yielded;
        if (yielded && mode != 2) {
            zoom.pause();
            dim.target(0f, mode, false, now);
            dim.pause();
            touchUntil = 0L;
            touching = false;
        } else {
            zoom.mode(mode, false, now);
            dim.target(target.getAodBrightness(), mode, false, now);
        }
        updateAnimation();
        if (!yielded && visible) invalidate.run();
    }

    @Override
    public void setMode(int nextMode, boolean animate) {
        if (closed) return;
        long now = System.nanoTime();
        mode = nextMode;
        if (musicYielded && nextMode != 2) {
            zoom.mode(nextMode, false, now);
            dim.target(0f, nextMode, false, now);
            glassState.onModeChanged(nextMode, false, now, lockEngine);
            touchUntil = 0L;
            touching = false;
            if (nextMode == 0) {
                main.postAtFrontOfQueue(() -> {
                    if (closed || controller == null) return;
                    try {
                        api.call(controller, "stopAnim");
                        running = false;
                    } catch (Exception e) {
                        Log.w(TAG, "Liquid screen-off freeze failed", e);
                    }
                });
            }
            updateAnimation();
            return;
        }
        zoom.mode(nextMode, animate, now);
        dim.target(target.getAodBrightness(), nextMode, animate, now);
        glassState.onModeChanged(nextMode, animate, now, lockEngine);
        if (nextMode == 0 && !target.getAodAnimation()) {
            touchUntil = 0L;
            touching = false;
            main.postAtFrontOfQueue(() -> {
                if (closed || controller == null) return;
                try {
                    api.call(controller, "stopAnim");
                    running = false;
                } catch (Exception e) {
                    Log.w(TAG, "Liquid screen-off freeze failed", e);
                }
            });
        }
        updateAnimation();
        if (visible) invalidate.run();
    }

    @Override
    public void updateTuning(VivoServiceTarget next) throws Exception {
        if (closed) return;
        long now = System.nanoTime();
        boolean cropChanged = !target.sameCrop(next);
        boolean zoomChanged = target.getWallpaperZoom() != next.getWallpaperZoom();
        boolean aodAnimChanged = target.getAodAnimation() != next.getAodAnimation();
        boolean aodBrightChanged = Math.abs(target.getAodBrightness() - next.getAodBrightness()) > 0.005f;
        int nextSens = next.getSensitivity();
        target = next;

        if (cropChanged && layer != null) {
            VivoPhotoViewport vp = new VivoPhotoViewport();
            vp.restore(next.getCropX(), next.getCropY(), next.getCropZoom());
            staticCrop.restore(next.getCropX(), next.getCropY(), next.getCropZoom());
            layer.crop(vp);
            if (liquidRegion != null) {
                liquidRegion.updateCrop(next.getCropX(), next.getCropY(), next.getCropZoom());
            }
            if (liquidMask != null) {
                applyLiquidWeights(api.call(controller, "getConfig"), vp);
                api.call(controller, "onGLSurfaceChanged", new Class<?>[]{int.class, int.class}, width, height);
                if (!next.getLiquidAutoMotion()) {
                    main.post(() -> {
                        if (!closed) {
                            try {
                                idleLiquid();
                            } catch (Exception e) {
                                Log.w(TAG, "Liquid crop idle failed", e);
                            }
                        }
                    });
                }
            }
            api.call(controller, "reLoadSource", new Class<?>[]{api.type("com.android.systemui.plugins.IVAGLayer")}, layerContract);
        }
        if (zoomChanged) {
            zoom.enabled(effectiveWallpaperZoom(), mode, now);
        }
        if (aodBrightChanged) {
            dim.target(next.getAodBrightness(), mode, true, now);
        }
        glassState.updateConfig(next.getTexStyle(), next.getTexScope(), mode, now, lockEngine);
        if (aodAnimChanged) {
            updateAnimation();
        }
        main.post(() -> {
            if (!closed && liquidSensitivity != null) {
                liquidSensitivity.relative(nextSens);
            }
        });
        if (visible) invalidate.run();
    }

    private boolean isStaticDesktopMode() {
        return target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY
            && mode == 2
            && glassPass.hasPhotoTexture();
    }

    @Override
    public boolean shouldKeepAnimating() {
        if (closed || !visible) return false;
        if (musicYielded && mode != 2) return false;
        if (zoom.active() || dim.active() || glassState.isAnimating()) return true;
        if (target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY && mode == 2) return false;
        if (SystemClock.uptimeMillis() < touchUntil) return true;
        if (mode == 0 && !target.getAodAnimation()) return false;
        return target.getLiquidAutoMotion();
    }

    private boolean shouldRunEngine() {
        if (!visible) return false;
        if (musicYielded && mode != 2) return false;
        if (target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY && mode == 2) return false;
        return mode != 0 || target.getAodAnimation();
    }

    private void updateAnimation() {
        final boolean wantRun = shouldRunEngine();
        final boolean autoMotion = target.getLiquidAutoMotion();
        main.post(() -> {
            if (closed || controller == null) return;
            try {
                if (running == wantRun) return;
                if (!wantRun) {
                    touchUntil = 0L;
                    touching = false;
                    api.call(controller, "stopAnim");
                } else if (autoMotion) {
                    api.call(controller, "playAnim");
                } else {
                    idleLiquid();
                }
                running = wantRun;
                if (wantRun) invalidate.run();
            } catch (Exception e) {
                Log.w(TAG, "Vivo liquid lifecycle failed", e);
            }
        });
    }

    @Override
    public void onTouch(int action, float x, float y) {
        if (closed || !visible || liquidRegion == null) return;
        if (mode == 0 || (musicYielded && mode != 2)) return;
        if (target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY && mode == 2) return;
        if (action == 0) {
            touching = liquidRegion.hit(x, y, drawnScale);
        }
        if (!touching) return;
        if (action == 1 || action == 3) {
            touching = false;
        }
        touchUntil = SystemClock.uptimeMillis() + 5000L;
        final float tx = 0.5f + (x - 0.5f) / drawnScale;
        final float ty = 0.4f + (y - 0.4f) / drawnScale;
        main.post(() -> {
            if (closed || !visible || controller == null) return;
            try {
                String json = "{\"data\":{\"eventAction\":" + action + ",\"x\":" + tx + ",\"y\":" + ty + "}}";
                Object touch = bean(BASE + "bean.TouchDataBean", json);
                api.call(controller, "onWallpaperTouchEvent", new Class<?>[]{touch.getClass()}, touch);
            } catch (Exception e) {
                Log.w(TAG, "Vivo liquid touch unavailable", e);
            }
        });
        invalidate.run();
    }

    @Override
    public boolean hitLiquidRegion(float x, float y) {
        if (target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY && mode == 2) return false;
        return !closed && liquidRegion != null && liquidRegion.hit(x, y, drawnScale);
    }

    @Override
    public boolean isLiquidAnimating() {
        if (closed || !visible || mode == 0 || (musicYielded && mode != 2)) return false;
        if (target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY && mode == 2) return false;
        if (SystemClock.uptimeMillis() < touchUntil) return true;
        return target.getLiquidAutoMotion();
    }

    @Override
    public void setSystemFullAodScaling(boolean active) {
        if (closed || systemFullAodScaling == active) return;
        systemFullAodScaling = active;
        zoom.enabled(effectiveWallpaperZoom(), mode, System.nanoTime());
        if (visible) invalidate.run();
    }

    @Override
    public VivoLiquidTouchMap buildTouchMap() {
        if (closed || liquidRegion == null) return null;
        return liquidRegion.buildTouchMap(target.sceneKey(), effectiveWallpaperZoom());
    }

    @Override
    public boolean preArmUnlockDissolve(long now) throws Exception {
        if (closed || lockEngine) return false;
        if (!glassState.preArmForUnlock()) return false;
        drawAtInternal(now, glassState.currentProg());
        return true;
    }

    @Override
    public boolean clearUnlockDissolvePreArm(long now) throws Exception {
        if (closed || lockEngine) return false;
        if (!glassState.clearPreArm()) return false;
        drawAtInternal(now, 0f);
        return true;
    }

    @Override
    public void drawAt(long now) throws Exception {
        if (closed) return;
        float texProg = glassState.sample(now, mode, lockEngine);
        drawAtInternal(now, texProg);
    }

    private void drawAtInternal(long now, float texProg) throws Exception {
        drain();
        float scale = zoom.sample(now);
        drawnScale = scale;
        if (isStaticDesktopMode()) {
            glassPass.drawStaticPhoto(
                staticCrop,
                scale,
                width,
                height,
                glassState.activeStyle(),
                texProg,
                glassState.maskOffX(),
                glassState.maskOffY()
            );
            dimPass.draw(dim.sample(now), width, height);
            return;
        }
        api.call(render, "glSurfaceDraw");
        Object matrix = api.call(render, "getMatrixManager");
        api.call(matrix, "c");
        try {
            api.call(matrix, "i", new Class<?>[]{float.class, float.class, float.class}, 0f, height * 0.1f * (1f - scale), 0f);
            api.call(matrix, "e", new Class<?>[]{float.class, float.class}, scale, scale);
            if (uprightLiquid()) {
                api.call(matrix, "d", new Class<?>[]{float.class, float.class, float.class}, 180f, 1f, 0f);
            }
            api.call(controller, "onGLSurfaceDraw");
        } finally {
            api.call(matrix, "b");
        }
        if (regionPass != null && liquidRegion != null) {
            regionPass.draw(liquidRegion.crop, scale, width, height);
        }
        if (glassState.activeStyle() > VivoFlashSpec.TEX_STYLE_NONE && texProg > 0.001f) {
            glassPass.drawFromFramebuffer(
                width,
                height,
                glassState.activeStyle(),
                texProg,
                glassState.maskOffX(),
                glassState.maskOffY()
            );
        }
        dimPass.draw(dim.sample(now), width, height);
    }

    private void drain() {
        for (Runnable r; (r = glTasks.poll()) != null; ) {
            r.run();
        }
    }

    @Override
    public void prepareStopOnMain() {
        visible = false;
        touchUntil = 0L;
        touching = false;
        if (mainStopped) return;
        mainStopped = true;
        main.removeCallbacksAndMessages(null);
        try {
            if (controller != null) {
                api.call(controller, "stopAnim");
                if (liquidSensitivity != null) liquidSensitivity.close();
                api.call(controller, "destroy");
            }
        } catch (Exception e) {
            Log.w(TAG, "Vivo liquid prepareStopOnMain failed", e);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        visible = false;
        touchUntil = 0L;
        touching = false;
        if (!mainStopped) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                prepareStopOnMain();
            } else {
                FutureTask<Void> shutdown = new FutureTask<>(() -> {
                    prepareStopOnMain();
                    return null;
                });
                main.post(shutdown);
                try {
                    shutdown.get(3, TimeUnit.SECONDS);
                } catch (Exception e) {
                    Log.w(TAG, "Vivo liquid release incomplete", e);
                }
            }
        }
        drain();
        closed = true;
        main.removeCallbacksAndMessages(null);
        glTasks.clear();
        dimPass.close();
        glassPass.close();
        if (layer != null) {
            layer.close();
            layer = null;
        }
        if (regionPass != null) {
            regionPass.close();
            regionPass = null;
        }
        if (liquidRegion != null) {
            liquidRegion.close();
            liquidRegion = null;
        }
        liquidMask = null;
        GLES30.glUseProgram(0);
        GLES30.glBindVertexArray(0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
    }

    /** 液态壁纸 IVAGLayer 纹理协议实现（支持 style 1 正向上传与 style 2-4 垂直翻转上传）。 */
    private static final class LiquidTextureLayer implements InvocationHandler, AutoCloseable {
        final Object proxy;
        private final List<Integer> images = new ArrayList<>(1);
        private final List<Size> sizes = new ArrayList<>(1);
        private final List<Rect> crops = new ArrayList<>(1);
        private final List<Integer> owned = new ArrayList<>(3);
        private final HashMap<Integer, Object> values = new HashMap<>();
        private final Size screen;
        private final boolean flipY;
        private final int subjectTex;
        private final int doodleTex;
        private final Size subjectSize;
        private final Size doodleSize;

        LiquidTextureLayer(
            VivoCalls api,
            Object render,
            int width,
            int height,
            Bitmap photo,
            Bitmap mask,
            Bitmap painted,
            VivoPhotoViewport viewport,
            boolean background,
            boolean flipY,
            boolean displayP3
        ) throws Exception {
            this.screen = new Size(width, height);
            this.flipY = flipY;
            try {
                Bitmap upload = VivoColorSpace.convert(photo, displayP3);
                int texId;
                try {
                    texId = uploadTexture(api, render, upload);
                } finally {
                    if (upload != photo) upload.recycle();
                }
                images.add(texId);
                sizes.add(new Size(photo.getWidth(), photo.getHeight()));
                crop(viewport);

                int rawMask = mask == null ? 0 : uploadTexture(api, render, mask);
                if (background && mask != null) {
                    Bitmap inverse = mask.copy(Bitmap.Config.ARGB_8888, true);
                    try {
                        int mw = inverse.getWidth();
                        int mh = inverse.getHeight();
                        int[] pixels = new int[mw * mh];
                        inverse.getPixels(pixels, 0, mw, 0, 0, mw, mh);
                        for (int i = 0; i < pixels.length; i++) {
                            pixels[i] = 0xff000000 | (~pixels[i] & 0xffffff);
                        }
                        inverse.setPixels(pixels, 0, mw, 0, 0, mw, mh);
                        subjectTex = uploadTexture(api, render, inverse);
                    } finally {
                        inverse.recycle();
                    }
                } else {
                    subjectTex = rawMask;
                }
                doodleTex = painted == null ? rawMask : uploadTexture(api, render, painted);
                subjectSize = mask == null ? screen : new Size(mask.getWidth(), mask.getHeight());
                doodleSize = painted == null ? subjectSize : new Size(painted.getWidth(), painted.getHeight());

                values.put(10, 0);
                values.put(11, 1001);
                values.put(12, 0);
                Class<?> contract = api.type("com.android.systemui.plugins.IVAGLayer");
                this.proxy = Proxy.newProxyInstance(contract.getClassLoader(), new Class<?>[]{contract}, this);
            } catch (Exception e) {
                close();
                throw e;
            }
        }

        private int uploadTexture(VivoCalls api, Object render, Bitmap image) throws Exception {
            Bitmap upload = image;
            if (flipY) {
                Matrix flip = new Matrix();
                flip.setScale(1f, -1f);
                upload = Bitmap.createBitmap(image, 0, 0, image.getWidth(), image.getHeight(), flip, true);
            }
            Object texture;
            try {
                texture = api.call(render, "loadTexture", new Class<?>[]{Bitmap.class}, upload);
            } finally {
                if (upload != image) upload.recycle();
            }
            int id = (Integer) api.get(texture, "a");
            if (id <= 0) throw new IllegalStateException("Vivo liquid texture upload failed");
            owned.add(id);
            return id;
        }

        void crop(VivoPhotoViewport viewport) {
            crops.clear();
            for (Size size : sizes) {
                VivoPhotoViewport p = new VivoPhotoViewport();
                p.dimensions(size.getWidth(), size.getHeight(), screen.getWidth(), screen.getHeight());
                if (viewport != null) {
                    p.restore(viewport.centerX(), viewport.centerY(), viewport.zoom());
                }
                crops.add(new Rect(
                    Math.round(p.left() * size.getWidth()),
                    Math.round(p.top() * size.getHeight()),
                    Math.round((p.left() + p.width()) * size.getWidth()),
                    Math.round((p.top() + p.height()) * size.getHeight())
                ));
            }
        }

        @Override
        public Object invoke(Object ignored, Method method, Object[] args) {
            switch (method.getName()) {
                case "toString": return "HyperExtreme VivoLiquid layer";
                case "hashCode": return System.identityHashCode(this);
                case "equals": return ignored == args[0];
                case "getInTexId": return images.get(0);
                case "getInTexIds": return images;
                case "getInTexSize":
                case "getOriginImageSize": return sizes.get(0);
                case "getInTexSizes": return sizes;
                case "getFromRect": return crops.get(0);
                case "getInScreenTexFromRects":
                case "getOutScreenTexFromRects": return crops;
                case "getInScreenSize":
                case "getOutScreenSize":
                case "getOutFboSize": return screen;
                case "getMaskTexId": return subjectTex;
                case "getMaskTexIds": return Collections.nCopies(images.size(), subjectTex);
                case "getMaskTexSize": return subjectSize;
                case "getMaskTexFromRect": return new Rect(0, 0, subjectSize.getWidth(), subjectSize.getHeight());
                case "getDoodleMaskTexId": return doodleTex;
                case "getDoodleMaskTexSize": return doodleSize;
                case "getDoodleMaskTexFromRect": return new Rect(0, 0, doodleSize.getWidth(), doodleSize.getHeight());
                case "getExpandStatus": return Collections.nCopies(images.size(), 0);
                case "getExpandTexs": return Collections.nCopies(images.size(), 0);
                case "getExpandTexSizes": return sizes;
                case "getInScreenExpandTexFromRects":
                case "getOutScreenExpandTexFromRects": return crops;
                case "getExpandTexSize": return sizes.get(0);
                case "getExpandTexFromRect": return crops.get(0);
                case "getExpandTexId":
                case "getOutFboId":
                case "getViewType": return 0;
                case "getRenderParams": return "{}";
                case "getVertMat":
                    float[] matrix = new float[16];
                    android.opengl.Matrix.setIdentityM(matrix, 0);
                    return matrix;
                case "getValue": return values.get((Integer) args[0]);
                case "setValue": values.put((Integer) args[0], args[1]); return null;
                case "isKeySupport": return values.containsKey((Integer) args[0]);
                default: throw new UnsupportedOperationException("Unsupported IVAGLayer call: " + method.getName());
            }
        }

        @Override
        public void close() {
            if (owned.isEmpty()) return;
            int[] ids = new int[owned.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = owned.get(i);
            GLES20.glDeleteTextures(ids.length, ids, 0);
            owned.clear();
        }
    }
}
