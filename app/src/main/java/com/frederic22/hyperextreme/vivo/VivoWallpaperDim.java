package com.frederic22.hyperextreme.vivo;

/** AOD 与亮屏的平滑亮度/曝光过渡弹簧。 */
final class VivoWallpaperDim {
    private double value = 1.0;
    private double velocity;
    private double target = 1.0;
    private double omega = 2 * Math.PI / 0.5;
    private long previous;
    private boolean active;

    void target(float aodExposure, int mode, boolean animate, long now) {
        sample(now);
        double next = (mode == 0 && aodExposure > 0.01f) ? aodExposure : 1.0;
        if (!animate) {
            value = target = next;
            velocity = 0;
            active = false;
            previous = now;
            return;
        }
        if (Math.abs(next - target) < 0.001) return;
        target = next;
        omega = 2 * Math.PI / (mode == 0 ? 0.72 : 0.45);
        previous = now;
        active = true;
    }

    float sample(long now) {
        if (active) {
            // 灭屏降帧时单步最多 50ms，避免一次巨大 dt 把亮度弹簧打出过冲。
            double t = previous == 0L ? 0.0 : Math.min(0.05, Math.max(0.0, (now - previous) / 1e9));
            double x = value - target;
            double b = velocity + omega * x;
            double e = Math.exp(-omega * t);
            value = target + (x + b * t) * e;
            velocity = (velocity - omega * b * t) * e;
            if (Math.abs(value - target) < 0.00002 && Math.abs(velocity) < 0.0002) {
                value = target;
                velocity = 0;
                active = false;
            }
        }
        previous = now;
        return (float) value;
    }

    boolean active() {
        return active;
    }

    void pause() {
        value = target;
        velocity = 0;
        previous = 0L;
        active = false;
    }
}
