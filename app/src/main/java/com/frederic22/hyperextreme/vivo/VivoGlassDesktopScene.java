package com.frederic22.hyperextreme.vivo;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.opengl.EGL14;
import android.opengl.GLES30;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * 轻量级静态桌面场景（专供双 Engine 机型在「应用范围 = 仅锁屏」时承载桌面侧）：
 *
 * - 不实例化 Vivo 动态插件、不注册陀螺仪 / 流体传感器、不拦截桌面点击；
 * - 复用同一套 [VivoPhotoViewport] 裁切与 [VivoWallpaperZoom] 缩放；
 * - 通过 [VivoGlassPass] 直接零拷贝渲染静态原图与玻璃纹理，并支持「仅锁屏纹理 → 桌面无纹理」解锁溶解动画；
 * - 动画收敛后彻底停帧，桌面稳态零功耗。
 */
public final class VivoGlassDesktopScene implements VivoScene {

    private final int width;
    private final int height;
    private final Runnable invalidate;
    private final VivoPhotoViewport crop = new VivoPhotoViewport();
    private final VivoWallpaperZoom zoom = new VivoWallpaperZoom();
    private final VivoWallpaperDim dim = new VivoWallpaperDim();
    private final VivoDimPass dimPass = new VivoDimPass();
    private final VivoGlassPass glassPass = new VivoGlassPass();
    private final VivoGlassState glassState = new VivoGlassState();

    private VivoServiceTarget target;
    private int mode = 2;
    private volatile boolean visible;
    private volatile boolean closed;
    private boolean systemFullAodScaling;

    private boolean effectiveWallpaperZoom() {
        return target.getWallpaperZoom() && !systemFullAodScaling;
    }

    public VivoGlassDesktopScene(
        VivoEngineRuntime runtime,
        VivoServiceTarget initialTarget,
        int width,
        int height,
        int initialMode,
        Runnable invalidate
    ) throws Exception {
        this.target = initialTarget;
        this.width = width;
        this.height = height;
        this.mode = initialMode;
        this.invalidate = invalidate;

        long now = System.nanoTime();
        zoom.enabled(initialTarget.getWallpaperZoom(), initialMode, now);
        dim.target(initialTarget.getAodBrightness(), initialMode, false, now);
        glassState.init(initialTarget.getTexStyle(), initialTarget.getTexScope(), initialMode, now, false);

        Bitmap photo = loadPhoto(runtime, initialTarget);
        try {
            crop.dimensions(photo.getWidth(), photo.getHeight(), width, height);
            crop.restore(initialTarget.getCropX(), initialTarget.getCropY(), initialTarget.getCropZoom());
            boolean displayP3 = VivoColorSpace.isDisplayP3(
                EGL14.eglGetCurrentDisplay(),
                EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW)
            );
            glassPass.uploadPhoto(photo, displayP3);
        } finally {
            photo.recycle();
        }
    }

    private static Bitmap loadPhoto(VivoEngineRuntime runtime, VivoServiceTarget target) throws IOException {
        String photoPath = target.getPhotoPath();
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
        String asset = target.getFamily() == VivoFlashSpec.FAMILY_LIQUID
            ? "vivo/default/liquid.jpg"
            : "vivo/default/flash.jpg";
        try (InputStream in = runtime.getAssets().open(asset)) {
            Bitmap b = BitmapFactory.decodeStream(in);
            if (b == null) throw new IOException("无法解码内置壁纸 " + asset);
            return b;
        }
    }

    @Override
    public void setVisible(boolean value) {
        if (closed) return;
        boolean wasVisible = visible;
        visible = value;
        long now = System.nanoTime();
        if (!value) {
            zoom.pause();
            dim.pause();
            glassState.pauseToTarget();
        } else {
            if (!wasVisible && mode == 2) {
                glassState.consumePreArmOnDesktopVisible(now);
            }
            invalidate.run();
        }
    }

    @Override
    public void setMusicYielded(boolean yielded) {
        // 静态桌面不干预锁屏音乐封面
    }

    @Override
    public void setMode(int nextMode, boolean animate) {
        if (closed) return;
        long now = System.nanoTime();
        mode = nextMode;
        zoom.mode(nextMode, animate, now);
        dim.target(target.getAodBrightness(), nextMode, animate, now);
        glassState.onModeChanged(nextMode, animate, now, false);
        if (visible) invalidate.run();
    }

    @Override
    public void setSystemFullAodScaling(boolean active) {
        if (closed || systemFullAodScaling == active) return;
        systemFullAodScaling = active;
        zoom.enabled(effectiveWallpaperZoom(), mode, System.nanoTime());
        if (visible) invalidate.run();
    }

    @Override
    public void updateTuning(VivoServiceTarget next) {
        if (closed) return;
        long now = System.nanoTime();
        boolean cropChanged = !target.sameCrop(next);
        boolean zoomChanged = target.getWallpaperZoom() != next.getWallpaperZoom();
        boolean aodBrightChanged = Math.abs(target.getAodBrightness() - next.getAodBrightness()) > 0.005f;
        target = next;
        if (cropChanged) {
            crop.restore(next.getCropX(), next.getCropY(), next.getCropZoom());
        }
        if (zoomChanged) {
            zoom.enabled(effectiveWallpaperZoom(), mode, now);
        }
        if (aodBrightChanged) {
            dim.target(next.getAodBrightness(), mode, true, now);
        }
        glassState.updateConfig(next.getTexStyle(), next.getTexScope(), mode, now, false);
        if (visible) invalidate.run();
    }

    @Override
    public boolean preArmUnlockDissolve(long now) {
        if (closed) return false;
        if (!glassState.preArmForUnlock()) return false;
        drawAtInternal(now, glassState.currentProg());
        return true;
    }

    @Override
    public boolean clearUnlockDissolvePreArm(long now) {
        if (closed) return false;
        if (!glassState.clearPreArm()) return false;
        drawAtInternal(now, 0f);
        return true;
    }

    @Override
    public boolean shouldKeepAnimating() {
        if (closed || !visible) return false;
        return zoom.active() || dim.active() || glassState.isAnimating();
    }

    @Override
    public void drawAt(long now) {
        if (closed) return;
        float texProg = glassState.sample(now, mode, false);
        drawAtInternal(now, texProg);
    }

    private void drawAtInternal(long now, float texProg) {
        float scale = zoom.sample(now);
        glassPass.drawStaticPhoto(
            crop,
            scale,
            width,
            height,
            glassState.activeStyle(),
            texProg,
            glassState.maskOffX(),
            glassState.maskOffY()
        );
        dimPass.draw(dim.sample(now), width, height);
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        visible = false;
        dimPass.close();
        glassPass.close();
        GLES30.glUseProgram(0);
        GLES30.glBindVertexArray(0);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0);
    }
}
