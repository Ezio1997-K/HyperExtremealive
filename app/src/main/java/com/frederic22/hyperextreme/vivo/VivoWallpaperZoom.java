package com.frederic22.hyperextreme.vivo;

/** 系统三态缩放弹簧（仅缩放壁纸本身，绕 (0.5, 0.4) 缩放 1.00 <-> 1.05）。 */
final class VivoWallpaperZoom {
    private double value = 1.05;
    private double velocity;
    private double target = 1.05;
    private double omega = 2 * Math.PI / 0.5;
    private long previous;
    private boolean active;
    private boolean enabled = true;

    void enabled(boolean value, int mode, long now) {
        enabled = value;
        mode(mode, false, now);
    }

    void mode(int mode, boolean animate, long now) {
        sample(now);
        double next = (!enabled || mode == 0) ? 1.0 : 1.05;
        if (!animate) {
            value = target = next;
            velocity = 0;
            active = false;
            previous = now;
            return;
        }
        if (target == next) return;
        target = next;
        omega = 2 * Math.PI / (mode == 0 ? 0.72 : 0.5);
        previous = now;
        active = true;
    }

    float sample(long now) {
        if (active) {
            // 灭屏降帧时单步最多 50ms，避免一次巨大 dt 把临界阻尼弹簧打出过冲。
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
