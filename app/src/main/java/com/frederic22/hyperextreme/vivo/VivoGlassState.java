package com.frederic22.hyperextreme.vivo;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 液态 / 闪卡玻璃纹理动画与跨 Engine 连续性状态机（纯 Java，运行在 `:vivo_wallpaper` 进程 GL 线程）。
 *
 * 并发与一致性保证：
 * - 锁屏 Engine 向桌面 Engine 传递的 `(generation, texStyle, lockTexProg, maskOffX, maskOffY)`
 *   封装为单一不可变 [SharedSnapshot] 对象并通过单个 `volatile` 引用原子发布，杜绝字段撕裂；
 * - 桌面 Engine 仅按实际读取的 `generation` 记录本地 `consumedGeneration` 消费，绝不回写清空全局共享状态，
 *   避免覆盖锁屏 Engine 新发布的进度；
 * - 动画曲线：浮现（直纹/曲纹 850 ms cubic-bezier，磨砂 1500 ms 线性）；
 *   解锁溶解（直纹/曲纹 420 ms cubic-bezier，磨砂 650 ms 线性）；AOD（mode == 0）恒为 0.0。
 */
final class VivoGlassState {

    private static final long EMERGE_RIB_NS = 850_000_000L;
    private static final long EMERGE_FROST_NS = 1_500_000_000L;
    private static final long DISSOLVE_RIB_NS = 420_000_000L;
    private static final long DISSOLVE_FROST_NS = 650_000_000L;

    /** 单一不可变跨 Engine 共享快照。 */
    static final class SharedSnapshot {
        final long generation;
        final int texStyle;
        final float lockTexProg;
        final float maskOffX;
        final float maskOffY;

        SharedSnapshot(long generation, int texStyle, float lockTexProg, float maskOffX, float maskOffY) {
            this.generation = generation;
            this.texStyle = texStyle;
            this.lockTexProg = lockTexProg;
            this.maskOffX = maskOffX;
            this.maskOffY = maskOffY;
        }
    }

    private static final AtomicLong sharedGenCounter = new AtomicLong(0L);
    private static volatile SharedSnapshot sharedSnapshot =
        new SharedSnapshot(0L, VivoFlashSpec.TEX_STYLE_NONE, 0f, 0.37f, 0.71f);

    private int texStyle = VivoFlashSpec.TEX_STYLE_NONE;
    private int texScope = VivoFlashSpec.TEX_SCOPE_DESKTOP;

    private float prog = 0f;
    private float startProg = 0f;
    private float targetProg = 0f;
    private long startNs = 0L;
    private long durationNs = 0L;
    private boolean useCurve = true;
    private boolean animating = false;
    private boolean preArmed = false;

    /** 本实例当前绑定的噪声偏移与锁屏/桌面代际号。 */
    private float localMaskOffX = 0.37f;
    private float localMaskOffY = 0.71f;
    private long activeLockGen = 0L;
    private long preArmedGen = -1L;
    private long consumedGen = -1L;

    static boolean wantsGlass(int style, int scope, int mode) {
        if (style <= VivoFlashSpec.TEX_STYLE_NONE || mode == 0) return false;
        if (mode == 1) {
            return scope == VivoFlashSpec.TEX_SCOPE_LOCK || scope == VivoFlashSpec.TEX_SCOPE_GLOBAL;
        }
        return scope == VivoFlashSpec.TEX_SCOPE_DESKTOP || scope == VivoFlashSpec.TEX_SCOPE_GLOBAL;
    }

    static SharedSnapshot currentSharedSnapshot() {
        return sharedSnapshot;
    }

    static void resetSharedForTest() {
        sharedGenCounter.set(0L);
        sharedSnapshot = new SharedSnapshot(0L, VivoFlashSpec.TEX_STYLE_NONE, 0f, 0.37f, 0.71f);
    }

    int activeStyle() {
        return texStyle;
    }

    int scope() {
        return texScope;
    }

    float maskOffX() {
        return localMaskOffX;
    }

    float maskOffY() {
        return localMaskOffY;
    }

    boolean isAnimating() {
        return animating;
    }

    boolean isPreArmed() {
        return preArmed;
    }

    boolean isUnlockDissolveEnabled() {
        return texStyle > VivoFlashSpec.TEX_STYLE_NONE && texScope == VivoFlashSpec.TEX_SCOPE_LOCK;
    }

    private void publishLockSnapshot(long gen, int style, float lockProg, float offX, float offY) {
        sharedSnapshot = new SharedSnapshot(gen, style, lockProg, offX, offY);
    }

    void init(int style, int scope, int mode, long now, boolean isLockEngine) {
        this.texStyle = VivoFlashSpec.INSTANCE.normalizeTexStyle(style);
        this.texScope = VivoFlashSpec.INSTANCE.normalizeTexScope(scope);
        SharedSnapshot snap = sharedSnapshot;
        this.localMaskOffX = snap.maskOffX;
        this.localMaskOffY = snap.maskOffY;
        boolean want = wantsGlass(this.texStyle, this.texScope, mode);
        this.prog = want ? 1f : 0f;
        this.startProg = this.prog;
        this.targetProg = this.prog;
        this.animating = false;
        this.preArmed = false;
        this.preArmedGen = -1L;
        if (isLockEngine) {
            if (mode == 1 && want) {
                activeLockGen = sharedGenCounter.incrementAndGet();
                publishLockSnapshot(activeLockGen, this.texStyle, this.prog, localMaskOffX, localMaskOffY);
            } else if (mode == 0) {
                activeLockGen = 0L;
                publishLockSnapshot(0L, VivoFlashSpec.TEX_STYLE_NONE, 0f, localMaskOffX, localMaskOffY);
            }
        }
    }

    void updateConfig(int style, int scope, int mode, long now, boolean isLockEngine) {
        int nextStyle = VivoFlashSpec.INSTANCE.normalizeTexStyle(style);
        int nextScope = VivoFlashSpec.INSTANCE.normalizeTexScope(scope);
        if (nextStyle == this.texStyle && nextScope == this.texScope) return;
        this.texStyle = nextStyle;
        this.texScope = nextScope;
        boolean want = wantsGlass(nextStyle, nextScope, mode);
        this.prog = want ? 1f : 0f;
        this.startProg = this.prog;
        this.targetProg = this.prog;
        this.animating = false;
        this.preArmed = false;
        this.preArmedGen = -1L;
        if (isLockEngine) {
            if (mode == 1 && want) {
                activeLockGen = sharedGenCounter.incrementAndGet();
                publishLockSnapshot(activeLockGen, nextStyle, this.prog, localMaskOffX, localMaskOffY);
            } else {
                activeLockGen = 0L;
                publishLockSnapshot(0L, VivoFlashSpec.TEX_STYLE_NONE, 0f, localMaskOffX, localMaskOffY);
            }
        }
    }

    void onModeChanged(int nextMode, boolean animate, long now, boolean isLockEngine) {
        sample(now, nextMode, false);
        if (nextMode == 0) {
            prog = 0f;
            startProg = 0f;
            targetProg = 0f;
            animating = false;
            preArmed = false;
            preArmedGen = -1L;
            if (isLockEngine) {
                activeLockGen = 0L;
                publishLockSnapshot(0L, VivoFlashSpec.TEX_STYLE_NONE, 0f, localMaskOffX, localMaskOffY);
            }
            return;
        }

        boolean want = wantsGlass(texStyle, texScope, nextMode);
        if (want) {
            preArmed = false;
            preArmedGen = -1L;
            if (isLockEngine && nextMode == 1) {
                if (activeLockGen == 0L || prog < 0.01f) {
                    activeLockGen = sharedGenCounter.incrementAndGet();
                    if (texStyle == VivoFlashSpec.TEX_STYLE_FROSTED && prog < 0.01f) {
                        localMaskOffX = (float) (Math.random() * 32.0);
                        localMaskOffY = (float) (Math.random() * 32.0);
                    }
                }
            }
            if (animate && prog < 0.999f) {
                startProg = prog;
                targetProg = 1f;
                startNs = now;
                durationNs = (texStyle == VivoFlashSpec.TEX_STYLE_FROSTED) ? EMERGE_FROST_NS : EMERGE_RIB_NS;
                useCurve = (texStyle != VivoFlashSpec.TEX_STYLE_FROSTED);
                animating = true;
            } else {
                prog = 1f;
                startProg = 1f;
                targetProg = 1f;
                animating = false;
            }
            if (isLockEngine && nextMode == 1) {
                publishLockSnapshot(activeLockGen, texStyle, prog, localMaskOffX, localMaskOffY);
            }
            return;
        }

        // 仅锁屏纹理 -> 解锁到桌面：按不可变快照 generation 原子消费，触发平滑溶解（1.0 -> 0.0）
        if (nextMode == 2 && texStyle > VivoFlashSpec.TEX_STYLE_NONE && texScope == VivoFlashSpec.TEX_SCOPE_LOCK) {
            float dissolveStart = 0f;
            boolean shouldDissolve = animate || preArmed;
            SharedSnapshot snap = sharedSnapshot;
            if (shouldDissolve) {
                if (prog > 0.01f && !preArmed) {
                    // 单 Engine 原地 1 -> 2 过渡
                    dissolveStart = prog;
                } else {
                    boolean hasUnconsumedShared = snap.generation > 0L
                        && snap.generation != consumedGen
                        && snap.texStyle == texStyle
                        && snap.lockTexProg > 0.02f;
                    if (hasUnconsumedShared) {
                        dissolveStart = Math.min(1f, snap.lockTexProg);
                        localMaskOffX = snap.maskOffX;
                        localMaskOffY = snap.maskOffY;
                        consumedGen = snap.generation;
                    } else if (preArmed) {
                        dissolveStart = 1f;
                        if (snap.generation > 0L && snap.texStyle == texStyle) {
                            localMaskOffX = snap.maskOffX;
                            localMaskOffY = snap.maskOffY;
                            consumedGen = snap.generation;
                        } else if (preArmedGen > 0L) {
                            consumedGen = preArmedGen;
                        }
                    }
                }
            }
            preArmed = false;
            preArmedGen = -1L;
            if (dissolveStart > 0.01f) {
                prog = dissolveStart;
                startProg = dissolveStart;
                targetProg = 0f;
                startNs = now;
                durationNs = (texStyle == VivoFlashSpec.TEX_STYLE_FROSTED) ? DISSOLVE_FROST_NS : DISSOLVE_RIB_NS;
                useCurve = (texStyle != VivoFlashSpec.TEX_STYLE_FROSTED);
                animating = true;
                return;
            }
        }

        prog = 0f;
        startProg = 0f;
        targetProg = 0f;
        animating = false;
        preArmed = false;
        preArmedGen = -1L;
    }

    /** 供纯桌面 Engine 在隐藏态锁屏亮起时预置 `prog = 1.0`，返回 true 表示本次需重绘并提交缓冲。 */
    boolean preArmForUnlock() {
        if (!isUnlockDissolveEnabled()) return false;
        SharedSnapshot snap = sharedSnapshot;
        if (snap.generation > 0L && snap.texStyle == texStyle) {
            localMaskOffX = snap.maskOffX;
            localMaskOffY = snap.maskOffY;
            preArmedGen = snap.generation;
        } else {
            preArmedGen = 0L;
        }
        prog = 1f;
        startProg = 1f;
        targetProg = 1f;
        animating = false;
        preArmed = true;
        return true;
    }

    /** 锁屏未解锁即重新灭屏时，将预置缓冲恢复为干净原图；若原本已是干净态则返回 false（不空交换缓冲）。 */
    boolean clearPreArm() {
        if (!preArmed && prog <= 0.001f) return false;
        prog = 0f;
        startProg = 0f;
        targetProg = 0f;
        animating = false;
        preArmed = false;
        preArmedGen = -1L;
        return true;
    }

    /** 桌面 Engine 变为可见时按不可变快照 generation 消费锁屏状态，启动平滑溶解动画。 */
    boolean consumePreArmOnDesktopVisible(long now) {
        if (!isUnlockDissolveEnabled()) {
            preArmed = false;
            preArmedGen = -1L;
            return false;
        }
        SharedSnapshot snap = sharedSnapshot;
        boolean hasUnconsumedShared = snap.generation > 0L
            && snap.generation != consumedGen
            && snap.texStyle == texStyle
            && snap.lockTexProg > 0.02f;
        if (!preArmed && !hasUnconsumedShared) {
            return false;
        }
        float start;
        if (hasUnconsumedShared) {
            start = Math.min(1f, snap.lockTexProg);
            localMaskOffX = snap.maskOffX;
            localMaskOffY = snap.maskOffY;
            consumedGen = snap.generation;
        } else {
            start = 1f;
            if (snap.generation > 0L && snap.texStyle == texStyle) {
                localMaskOffX = snap.maskOffX;
                localMaskOffY = snap.maskOffY;
                consumedGen = snap.generation;
            } else if (preArmedGen > 0L) {
                consumedGen = preArmedGen;
            }
        }
        preArmed = false;
        preArmedGen = -1L;
        prog = start;
        startProg = start;
        targetProg = 0f;
        startNs = now;
        durationNs = (texStyle == VivoFlashSpec.TEX_STYLE_FROSTED) ? DISSOLVE_FROST_NS : DISSOLVE_RIB_NS;
        useCurve = (texStyle != VivoFlashSpec.TEX_STYLE_FROSTED);
        animating = true;
        return true;
    }

    float sample(long now, int currentMode, boolean isLockEngine) {
        if (currentMode == 0) {
            prog = 0f;
            animating = false;
            return 0f;
        }
        if (animating) {
            long elapsed = Math.max(0L, now - startNs);
            float t = durationNs <= 0L ? 1f : Math.min(1f, (float) elapsed / (float) durationNs);
            float eased = useCurve ? evalTexCurve(t) : t;
            prog = startProg + (targetProg - startProg) * eased;
            if (t >= 1f) {
                prog = targetProg;
                animating = false;
            }
        }
        if (isLockEngine && currentMode == 1 && wantsGlass(texStyle, texScope, 1)) {
            if (activeLockGen == 0L) {
                activeLockGen = sharedGenCounter.incrementAndGet();
            }
            publishLockSnapshot(activeLockGen, texStyle, prog, localMaskOffX, localMaskOffY);
        }
        return prog;
    }

    void pauseToTarget() {
        if (!animating) return;
        prog = targetProg;
        startProg = targetProg;
        animating = false;
    }

    private static float evalTexCurve(float x) {
        if (x <= 0f) return 0f;
        if (x >= 1f) return 1f;
        float t = x;
        for (int i = 0; i < 6; i++) {
            float mt = 1f - t;
            float bx = 3f * mt * mt * t * 0.23f + 3f * mt * t * t * 0.16f + t * t * t;
            float dx = 3f * mt * mt * 0.23f + 6f * mt * t * (0.16f - 0.23f) + 3f * t * t * (1f - 0.16f);
            if (Math.abs(dx) < 1e-5f) break;
            t = Math.max(0f, Math.min(1f, t - (bx - x) / dx));
        }
        float mt = 1f - t;
        float y = 3f * mt * mt * t * 0.09f + 3f * mt * t * t * 1.0f + t * t * t;
        return Math.max(0f, Math.min(1f, y));
    }
}
