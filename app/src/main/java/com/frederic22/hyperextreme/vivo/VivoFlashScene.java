package com.frederic22.hyperextreme.vivo;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.graphics.Rect;
import android.opengl.EGL14;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.Looper;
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
 * 闪卡壁纸（FlashCard，全量 5 款光效 + 15 种光斑图案 + 4 档共享蒙版范围）独立 GL 场景控制器。
 *
 * 仅运行在独立 `:vivo_wallpaper` 进程的 GL 线程上，通过 [VivoEngineRuntime] 驱动
 * Vivo 原版 `EffectsCardPreRender` 与 `GLEffectsCardWallpaperPrePlugin`。
 */
public final class VivoFlashScene implements VivoScene {
    private static final String TAG = "VIVO_FLASH";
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
    private Object plugin;
    private FlashTextureLayer layer;
    private Object layerContract;
    private VivoSensorGain sensorGain;

    private VivoServiceTarget target;
    private int mode = 2;
    private volatile boolean mainStopped;
    private volatile boolean closed;
    private volatile boolean visible;
    private volatile boolean flashReady;
    private volatile boolean musicYielded;
    private boolean visibilitySet;
    private boolean running;
    private boolean systemFullAodScaling;

    private boolean effectiveWallpaperZoom() {
        return target.getWallpaperZoom() && !systemFullAodScaling;
    }

    public VivoFlashScene(
        Context host,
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
        Bitmap subject = loadMask(runtime, initialTarget.getSubjectPath(), initialTarget.getPhotoPath().isEmpty(), false);
        Bitmap paint = loadMask(runtime, initialTarget.getPaintPath(), initialTarget.getPhotoPath().isEmpty(), true);
        try {
            Object settings = api.make(RENDER_PKG + "b", new Class<?>[0]);
            api.set(settings, "designWidth", width);
            api.set(settings, "designHeight", height);
            Object environment = api.make("a5.l", new Class<?>[]{Context.class}, runtime);
            render = api.make(
                BASE + "plugin.effectscard.EffectsCardPreRender",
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
                            return "HyperExtreme VivoFlash host";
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
            layer = new FlashTextureLayer(api, render, width, height, photo, subject, paint, vp, backgroundArea, displayP3);
            layerContract = layer.proxy;
            Class<?> layerType = api.type("com.android.systemui.plugins.IVAGLayer");

            Object data = bean(BASE + "PageContext$Data", "{}");
            Object wrap = api.make(BASE + "ThemeEditInterfaceWrap", new Class<?>[]{api.type(BASE + "PageManager")}, (Object) null);
            Object customBean = bean(BASE + "plugin.effectscard.EffectsCardCustomDataBean", buildEngineJson(initialTarget));
            api.set(data, "mEffectsCardCustomData", customBean);
            plugin = api.make(
                BASE + "plugin.effectscard.GLEffectsCardWallpaperPrePlugin",
                new Class<?>[]{Context.class, Context.class, data.getClass(), wrap.getClass(), String.class, String.class, String.class},
                runtime, runtime, data, wrap, "layer_img1_bg_wallpaper", runtime.getFilesDir().getPath(), "200115356"
            );
            api.set(plugin, "mCustomDataBean", customBean);
            api.set(plugin, "mRender", render);
            api.call(plugin, "loadFlashCardSource", new Class<?>[]{layerType}, layerContract);
            api.call(render, "setImageSRGBToP3Enable", new Class<?>[]{boolean.class}, false);
            api.call(render, "setVideoSRGBToP3Enable", new Class<?>[]{boolean.class}, false);

            controller = api.get(plugin, "mIEffectCtrl");
            if (controller == null) throw new IllegalStateException("Vivo FlashCard controller unavailable");
            Object config = api.get(controller, "g");
            api.call(
                config,
                "setCustomDataBean",
                new Class<?>[]{api.type(BASE + "plugin.effectscard.EffectsCardCustomDataBean")},
                api.get(plugin, "mCustomDataBean")
            );
            api.set(config, "a", 1);
            api.set(config, "b", false);
            api.set(config, "isPreview", true);
            layer.bindLiveFlashMask(api, controller, initialTarget.getArea());
            api.set(controller, "i", true);
            api.call(controller, "b", new Class<?>[]{int.class, int.class}, width, height);

            Object sensor = api.get(api.get(controller, "f"), "e");
            sensorGain = new VivoSensorGain(host.getApplicationContext(), api, sensor, initialTarget.getSensitivity());
        } catch (Exception e) {
            close();
            throw e;
        } finally {
            photo.recycle();
            if (subject != null) subject.recycle();
            if (paint != null) paint.recycle();
        }
    }

    private static String buildEngineJson(VivoServiceTarget t) throws Exception {
        boolean hasDoodled = !t.getPaintPath().isEmpty() || t.getPhotoPath().isEmpty();
        return new JSONObject()
            .put("service", "com.vivo.livewallpaper.box.wallpaper.FlashCard")
            .put("effectType", t.getStyle())
            .put("effectArea", t.getArea())
            .put("refractionGear", 1)
            .put("patternStyle", t.getPattern())
            .put("subjectState", true)
            .put("hasDoodled", hasDoodled)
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
        try (InputStream in = runtime.getAssets().open("vivo/default/flash.jpg")) {
            Bitmap b = BitmapFactory.decodeStream(in);
            if (b == null) throw new IOException("无法解码内置闪卡壁纸 vivo/default/flash.jpg");
            return b;
        }
    }

    private static Bitmap loadMask(VivoEngineRuntime runtime, String path, boolean defaultPhoto, boolean isPaint) {
        if (path != null && !path.isEmpty()) {
            File f = new File(path);
            if (f.isFile() && f.length() > 0L) {
                Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
                if (b != null) return b;
            }
        }
        if (!defaultPhoto) return null;
        String asset = isPaint ? "vivo/default/flash-doodle.png" : "vivo/default/flash-mask.png";
        try (InputStream in = runtime.getAssets().open(asset)) {
            Bitmap b = BitmapFactory.decodeStream(in);
            if (b == null) return null;
            if (isPaint && b.getWidth() == 1080 && b.getHeight() == 3600) {
                Bitmap cropped = Bitmap.createBitmap(b, 0, 1200, 1080, 2400);
                b.recycle();
                return cropped;
            }
            return b;
        } catch (IOException ignored) {
            return null;
        }
    }

    private Object bean(String type, String json) throws Exception {
        Object result = api.type("e3.l").getMethod("a", String.class, Class.class).invoke(null, json, api.type(type));
        if (result == null) throw new IllegalArgumentException("Invalid Vivo bean: " + type);
        return result;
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
            if (nextMode == 0 && sensorGain != null) sensorGain.stop();
            updateAnimation();
            return;
        }
        zoom.mode(nextMode, animate, now);
        dim.target(target.getAodBrightness(), nextMode, animate, now);
        glassState.onModeChanged(nextMode, animate, now, lockEngine);
        if (nextMode == 0 && sensorGain != null && !target.getAodAnimation()) {
            sensorGain.stop();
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
            api.call(controller, "e", new Class<?>[]{api.type("com.android.systemui.plugins.IVAGLayer")}, layerContract);
            layer.bindLiveFlashMask(api, controller, next.getArea());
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
            if (!closed && sensorGain != null) {
                sensorGain.relative(nextSens);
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
        return shouldRunSensor();
    }

    private boolean shouldRunSensor() {
        if (!visible) return false;
        if (musicYielded && mode != 2) return false;
        if (target.getApplyScope() == VivoFlashSpec.APPLY_SCOPE_LOCK_ONLY && mode == 2) return false;
        return mode != 0 || target.getAodAnimation();
    }

    private void updateAnimation() {
        final boolean wantRun = shouldRunSensor();
        if (!wantRun) flashReady = false;
        main.post(() -> {
            if (closed || controller == null) return;
            try {
                if (running == wantRun) {
                    if (wantRun && sensorGain != null) sensorGain.start();
                    return;
                }
                if (!wantRun) {
                    stopControllerOnMain();
                } else {
                    Object sensor = api.get(api.get(controller, "f"), "e");
                    api.set(sensor, "e", 0L);
                    api.set(sensor, "f", 0f);
                    api.set(sensor, "g", 0f);
                    api.set(sensor, "h", 0f);
                    api.call(controller, "a");
                    flashReady = true;
                    if (sensorGain != null) sensorGain.start();
                    invalidate.run();
                }
                running = wantRun;
            } catch (Exception e) {
                Log.w(TAG, "Vivo flash lifecycle failed", e);
            }
        });
    }

    @Override
    public void setSystemFullAodScaling(boolean active) {
        if (closed || systemFullAodScaling == active) return;
        systemFullAodScaling = active;
        zoom.enabled(effectiveWallpaperZoom(), mode, System.nanoTime());
        if (visible) invalidate.run();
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
            drawFlashNodes();
        } finally {
            api.call(matrix, "b");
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

    private void drawFlashNodes() throws Exception {
        Object animation = api.get(controller, "f");
        Object scene = api.get(controller, "c");
        Object node = api.get(scene, "i");
        Object parameters = api.get(node, "c");
        boolean ready = flashReady;
        api.set(parameters, "d", ready ? api.get(animation, "n") : 0f);
        api.set(parameters, "e", ready ? api.get(animation, "o") : 0f);
        api.set(parameters, "f", ready ? api.call(animation, "c") : 0f);
        api.set(parameters, "a", 1f);
        api.set(node, "m", api.get(api.get(controller, "g"), "surfaceType"));
        api.call(render, "push");
        try {
            Object matrix = api.call(render, "getMatrixManager");
            api.call(scene, "a", new Class<?>[]{matrix.getClass()}, matrix);
        } finally {
            api.call(render, "pop");
        }
    }

    private void stopControllerOnMain() throws Exception {
        if (sensorGain != null) sensorGain.close();
        Object animation = api.get(controller, "f");
        api.call(animation, "b");
        api.call(animation, "f");
        api.call(api.get(controller, "e"), "h");
    }

    private void drain() {
        for (Runnable r; (r = glTasks.poll()) != null; ) {
            r.run();
        }
    }

    @Override
    public void prepareStopOnMain() {
        visible = false;
        flashReady = false;
        if (mainStopped) return;
        mainStopped = true;
        main.removeCallbacksAndMessages(null);
        try {
            if (controller != null) {
                stopControllerOnMain();
                if (plugin != null) api.call(plugin, "stopDraw");
            }
        } catch (Exception e) {
            Log.w(TAG, "Vivo flash prepareStopOnMain failed", e);
        }
    }

    @Override
    public void close() {
        if (closed) return;
        visible = false;
        flashReady = false;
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
                    Log.w(TAG, "Vivo flash release incomplete", e);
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
        GLES30.glUseProgram(0);
        GLES30.glBindVertexArray(0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
    }

    /** 闪卡壁纸 IVAGLayer 纹理协议实现（支持主体/背景/涂抹/整图 4 档蒙版）。 */
    private static final class FlashTextureLayer implements InvocationHandler, AutoCloseable {
        final Object proxy;
        private final List<Integer> images = new ArrayList<>(1);
        private final List<Size> sizes = new ArrayList<>(1);
        private final List<Rect> crops = new ArrayList<>(1);
        private final List<Integer> owned = new ArrayList<>(3);
        private final HashMap<Integer, Object> values = new HashMap<>();
        private final Size screen;
        private final int subjectTex;
        private final int doodleTex;
        private final Size subjectSize;
        private final Size doodleSize;

        FlashTextureLayer(
            VivoCalls api,
            Object render,
            int width,
            int height,
            Bitmap photo,
            Bitmap mask,
            Bitmap painted,
            VivoPhotoViewport viewport,
            boolean background,
            boolean displayP3
        ) throws Exception {
            this.screen = new Size(width, height);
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
            Object texture = api.call(render, "loadTexture", new Class<?>[]{Bitmap.class}, image);
            int id = (Integer) api.get(texture, "a");
            if (id <= 0) throw new IllegalStateException("Vivo texture upload failed");
            owned.add(id);
            return id;
        }

        void bindLiveFlashMask(VivoCalls api, Object controller, int area) throws Exception {
            int id = (area == VivoLiquidSpec.AREA_PAINT) ? doodleTex : subjectTex;
            if (id == 0) return;
            List<?> entries = (List<?>) api.get(api.get(controller, "b"), "c");
            if (entries == null || entries.size() < 2) return;
            Object texture = api.call(api.get(entries.get(1), "a"), "getTexture");
            api.set(texture, "a", id);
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
                case "toString": return "HyperExtreme VivoFlash layer";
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
                    Matrix.setIdentityM(matrix, 0);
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
