package com.frederic22.hyperextreme.vivo;

/**
 * 锁屏选区单点手势识别器：不吞噬 MotionEvent，滑动解锁、长按与多指手势完全保留系统原生行为。
 */
public final class VivoLiquidTapGesture {
    private boolean selected;
    private boolean valid;
    private float downX;
    private float downY;
    private long downAt;
    private String scene = "";

    public boolean update(
            int action,
            int pointers,
            float x,
            float y,
            long at,
            boolean eligible,
            boolean hit,
            String key,
            float slop,
            long timeout
    ) {
        if (action == 0) {
            selected = valid = eligible && hit && pointers == 1;
            downX = x;
            downY = y;
            downAt = at;
            scene = key != null ? key : "";
        }
        if (!eligible || !scene.equals(key) || pointers != 1
                || at - downAt > timeout
                || Math.hypot(x - downX, y - downY) > slop
                || action == 3) {
            valid = false;
        }
        boolean tap = action == 1 && valid && hit;
        if (action == 1 || action == 3) {
            valid = false;
        }
        return tap;
    }

    public boolean suppressDoubleTap() {
        return selected;
    }
}
