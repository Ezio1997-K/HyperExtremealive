package com.frederic22.hyperextreme.vivo;

import android.graphics.Bitmap;
import android.graphics.Color;
import java.io.IOException;

/**
 * 将透明 RGBA 抠图（例如 `AicrVision` 输出）或灰度蒙版归一化为 Vivo 引擎期望的不透明黑白亮度纹理。
 */
public final class VivoMaskGeometry {
    private VivoMaskGeometry() {
    }

    public static Bitmap normalize(Bitmap source, int width, int height) throws IOException {
        float sourceAspect = (float) source.getWidth() / Math.max(1, source.getHeight());
        float targetAspect = (float) width / Math.max(1, height);
        if (Math.abs(sourceAspect / targetAspect - 1f) > 0.02f) {
            throw new IOException("蒙版与壁纸比例不一致，请使用与原图对齐的完整蒙版");
        }
        return normalizeTexture(source, width, height);
    }

    public static Bitmap normalizeTexture(Bitmap source, int width, int height) {
        int sw = Math.max(1, source.getWidth());
        int sh = Math.max(1, source.getHeight());
        int[] pixels = new int[sw * sh];
        source.getPixels(pixels, 0, sw, 0, 0, sw, sh);
        boolean hasAlpha = false;
        for (int pixel : pixels) {
            if (Color.alpha(pixel) < 255) {
                hasAlpha = true;
                break;
            }
        }
        for (int i = 0; i < pixels.length; i++) {
            int p = pixels[i];
            int value = hasAlpha
                    ? Color.alpha(p)
                    : (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000;
            pixels[i] = Color.rgb(value, value, value);
        }
        Bitmap normalized = Bitmap.createBitmap(pixels, sw, sh, Bitmap.Config.ARGB_8888);
        if (normalized.getWidth() == width && normalized.getHeight() == height) {
            return normalized;
        }
        try {
            return Bitmap.createScaledBitmap(normalized, Math.max(1, width), Math.max(1, height), true);
        } finally {
            normalized.recycle();
        }
    }
}
