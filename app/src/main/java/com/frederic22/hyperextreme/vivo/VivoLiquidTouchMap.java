package com.frederic22.hyperextreme.vivo;

import android.os.Bundle;

/**
 * 不可变屏幕空间选区位图快照（仅传递轻量位图与屏幕尺寸，无照片跨越 IPC 边界）。
 */
public final class VivoLiquidTouchMap {
    public final int width;
    public final int height;
    public final int screenWidth;
    public final int screenHeight;
    public final String scene;
    private final byte[] bits;

    public VivoLiquidTouchMap(
            int width,
            int height,
            int screenWidth,
            int screenHeight,
            String scene,
            byte[] bits
    ) {
        this.width = width;
        this.height = height;
        this.screenWidth = screenWidth;
        this.screenHeight = screenHeight;
        this.scene = scene != null ? scene : "";
        this.bits = bits.clone();
    }

    public boolean hit(float x, float y) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || x < 0f || y < 0f || x >= 1f || y >= 1f) {
            return false;
        }
        int index = (int) (y * height) * width + (int) (x * width);
        int byteIdx = index / 8;
        if (byteIdx < 0 || byteIdx >= bits.length) return false;
        return (bits[byteIdx] & (1 << (index % 8))) != 0;
    }

    public Bundle toBundle() {
        Bundle b = new Bundle();
        b.putInt("w", width);
        b.putInt("h", height);
        b.putInt("sw", screenWidth);
        b.putInt("sh", screenHeight);
        b.putString("scene", scene);
        b.putByteArray("bits", bits.clone());
        return b;
    }

    public static VivoLiquidTouchMap fromBundle(Bundle b) {
        if (b == null) return null;
        int w = b.getInt("w");
        int h = b.getInt("h");
        int sw = b.getInt("sw");
        int sh = b.getInt("sh");
        byte[] bits = b.getByteArray("bits");
        String scene = b.getString("scene", "");
        if (w < 1 || h < 1 || w > 512 || h > 512 || sw < 1 || sh < 1
                || bits == null || bits.length != (w * h + 7) / 8 || scene.length() > 8192) {
            return null;
        }
        return new VivoLiquidTouchMap(w, h, sw, sh, scene, bits);
    }
}
