package com.frederic22.hyperextreme.vivo;

/**
 * `:vivo_wallpaper` 独立进程共享的 GL 场景接口（闪卡壁纸与液态壁纸统一承载）。
 */
public interface VivoScene extends AutoCloseable {
    void setVisible(boolean value);

    void setMusicYielded(boolean yielded);

    void setMode(int nextMode, boolean animate);

    void updateTuning(VivoServiceTarget next) throws Exception;

    boolean shouldKeepAnimating();

    void drawAt(long now) throws Exception;

    default void onTouch(int action, float x, float y) {
    }

    default boolean hitLiquidRegion(float x, float y) {
        return false;
    }

    default boolean isLiquidAnimating() {
        return false;
    }

    default VivoLiquidTouchMap buildTouchMap() {
        return null;
    }

    /**
     * 主线程预停：由 `VivoWallpaperService.onDestroy()` / `onSurfaceDestroyed()` 在主线程先行调用，
     * 停止控制器与注销传感器，避免 GL 线程释放阶段反等主线程造成双向死锁。
     */
    default void prepareStopOnMain() {
    }

    @Override
    void close();
}
