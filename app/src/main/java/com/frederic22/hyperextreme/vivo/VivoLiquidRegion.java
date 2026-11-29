package com.frederic22.hyperextreme.vivo;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * 液态壁纸效果选区（供 GPU 区域遮罩恢复、预览点击命中与 SystemUI 锁屏手势位图共用）。
 */
public final class VivoLiquidRegion implements AutoCloseable {
    private static final float[] SAMPLES = {0.15f, 0.5f, 0.85f};
    public final Bitmap mask;
    public final VivoPhotoViewport crop = new VivoPhotoViewport();
    private final int photoWidth;
    private final int photoHeight;
    private final int width;
    private final int height;

    public VivoLiquidRegion(
            int area,
            float cropX,
            float cropY,
            float cropZoom,
            Bitmap photo,
            Bitmap subject,
            Bitmap paint,
            int width,
            int height
    ) {
        this.photoWidth = Math.max(1, photo.getWidth());
        this.photoHeight = Math.max(1, photo.getHeight());
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);

        Bitmap source = (area == 1) ? paint : subject;
        if (area == 4 || source == null) {
            mask = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
            // 缺失蒙版时绝不静默扩散成整图效果
            mask.eraseColor(area == 4 ? Color.WHITE : Color.BLACK);
        } else {
            mask = source.copy(Bitmap.Config.ARGB_8888, true);
            if (area == 3) {
                int mw = mask.getWidth();
                int mh = mask.getHeight();
                int[] pixels = new int[mw * mh];
                mask.getPixels(pixels, 0, mw, 0, 0, mw, mh);
                for (int i = 0; i < pixels.length; i++) {
                    int value = 255 - Color.red(pixels[i]);
                    pixels[i] = Color.rgb(value, value, value);
                }
                mask.setPixels(pixels, 0, mw, 0, 0, mw, mh);
            }
        }
        updateCrop(cropX, cropY, cropZoom);
    }

    public void updateCrop(float cropX, float cropY, float cropZoom) {
        crop.dimensions(photoWidth, photoHeight, width, height);
        crop.restore(cropX, cropY, cropZoom);
    }

    public boolean hit(float x, float y, float scale) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(scale)
                || scale <= 0f || x < 0f || x > 1f || y < 0f || y > 1f) {
            return false;
        }
        float sx = 0.5f + (x - 0.5f) / scale;
        float sy = 0.4f + (y - 0.4f) / scale;
        float u = crop.left() + sx * crop.width();
        float v = crop.top() + sy * crop.height();
        if (u < 0f || v < 0f || u >= 1f || v >= 1f) return false;
        int px = Math.min(mask.getWidth() - 1, Math.max(0, (int) (u * mask.getWidth())));
        int py = Math.min(mask.getHeight() - 1, Math.max(0, (int) (v * mask.getHeight())));
        return Color.red(mask.getPixel(px, py)) >= 128;
    }

    public VivoLiquidTouchMap buildTouchMap(String sceneKey, boolean wallpaperZoom) {
        int w = width >= height ? 256 : Math.max(1, Math.round(256f * width / height));
        int h = height >= width ? 256 : Math.max(1, Math.round(256f * height / width));
        byte[] bits = new byte[(w * h + 7) / 8];
        float scale = wallpaperZoom ? 1.05f : 1f;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                // 保守采样：避免在选区边缘误拦系统的双击息屏
                boolean selected = true;
                for (float dy : SAMPLES) {
                    for (float dx : SAMPLES) {
                        selected &= hit((x + dx) / w, (y + dy) / h, scale);
                    }
                }
                if (selected) {
                    int idx = y * w + x;
                    bits[idx / 8] |= (byte) (1 << (idx % 8));
                }
            }
        }
        return new VivoLiquidTouchMap(w, h, width, height, sceneKey, bits);
    }

    @Override
    public void close() {
        if (!mask.isRecycled()) mask.recycle();
    }
}
