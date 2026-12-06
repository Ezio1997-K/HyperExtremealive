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

    /** 双 Engine 解锁前静默预渲染一帧 `texProg=1.0` 到隐藏桌面缓冲，返回 true 表示本次实际完成了绘制。 */
    default boolean preArmUnlockDissolve(long now) throws Exception {
        return false;
    }

    /** 灭屏未解锁时清除隐藏桌面预渲染态，返回 true 表示本次实际完成了重绘。 */
    default boolean clearUnlockDissolvePreArm(long now) throws Exception {
        return false;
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
