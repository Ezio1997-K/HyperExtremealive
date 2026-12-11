# Xiaomi 17 Max / HyperOS 3 最近任务模糊兼容记录

## 目标与基线

- 设备：Xiaomi 17 Max（byron），HyperOS 3.0.308.0.WAFCNXM，Android 16 / SDK 36。
- 应用基线：HyperExtreme Alive 1.2，versionCode `1200001`，2026-12-06 发布。
- 目标：修复打开最近任务时，模糊背景仍显著采样原壁纸而非只呈现 Alive 动态壁纸的问题。
- 修改范围：用户 fork `Ezio1997-K/HyperExtremealive` 的独立分支 `fix/miui-recents-blur-byron`。不得直接推送上游 `XTG-xtg/HyperExtremealive` 或 fork 的 `main`。

## 已确认的证据

1. 2026-12-12 的 SurfaceFlinger dump 显示，桌面 Alive 根层 `he-adyn-desk#84497` 与 `Wallpaper BBQ wrapper#84492` 是 sibling；锁屏 Alive 层与锁屏 BBQ wrapper 也为 sibling。Alive 尚未处于 wrapper 子树中。
2. 同一 dump 的 `MiOutput PassBlur size:3` 列出原壁纸 BBQ wrapper、Alive BBQ layer、Launcher。故不能说模糊 pass“只采原壁纸”；原壁纸仍是一个输入来源，而输入列表本身不足以推断最终像素的具体混合权重。
3. 筛选日志显示 renderer 已运行（variant 1、此前累计提交 29,147 帧、错误 0）。初次 `viaBbq=true` 只说明 transaction 调用未抛异常，不证明 SurfaceFlinger 最终层级确实改变或持续保持。
4. AOD/壁纸层刷新附近，MIUI BBQ getter 对桌面和锁屏 parent 返回 invalid SurfaceControl；后续挂载回退为普通 wallpaper leash（`viaBbq=false`）。ROM 只读分析表明 getter 转发到 wallpaper service 当前 listener 提供的 SurfaceControl；这支持其有效期与 listener 生命周期相关的解释，但尚不能断言唯一根因。

## 本分支修复与构建状态

- 修复提交：[`c45a50b46ac05485a3e42ce62d2a0cf8d5fdee91`](https://github.com/Ezio1997-K/HyperExtremealive/commit/c45a50b46ac05485a3e42ce62d2a0cf8d5fdee91)。
- 代码：`app/src/main/java/com/frederic22/hyperextreme/hook/alivedynamic/AliveDynamicRenderer.kt`。
- 改动：BBQ parent 暂时失效时进行短 backoff 后恢复 probe/reparent；曾取到有效 BBQ parent 的设备之后以最高约 30 秒间隔低频重试；renderer 停止时取消重试；挂载签名记录实际使用的 parent，避免失败回退被误记为 BBQ 挂载成功。
- 本地 `:app:compileReleaseKotlin` 与 `git diff --check` 通过。GitHub Actions [run 48832158203](https://github.com/Ezio1997-K/HyperExtremealive/actions/runs/48832158203) 成功完成 `:app:assembleRelease`。
- 构建 APK 属性：package `com.xtg.hyperextremealive`；versionName `1.2`；versionCode `1200001`；大小 `154,364,372` bytes；SHA-256 `bde70bb52986bca93dbb02961c05b9bff22493f04ccc179c9b4e33fcdc57ed12`。为 Android Debug 签名，证书 SHA-256 `d10d353a4be376c2ec54570254dc886ddb56e64198bf4209fe07cb870f33de2b`。
- 该候选 APK 与之前诊断 APK 的证书不同，不能覆盖安装；卸载旧调试 APK 会清除应用本地设置/数据。

## 当前结论：仍待真机验证

本提交针对“BBQ parent 在 wallpaper listener 刷新后失效且没有恢复”的路径。**尚未在目标手机安装测试，不得将问题标记为已解决。** 之前的 dump 已证明仅 transaction 日志不足以代表实际父子层级。

后续测试应在用户安装候选 APK 并重新启用 Alive 动态壁纸后：

1. 复现进入/退出 AOD 或壁纸刷新，再打开最近任务。
2. 收集 `ALIVE_DYN` / `BBQ_DIAG` 相关 logcat，检查 invalid parent 后是否重新获得有效 BBQ parent，是否实际以 `viaBbq=true` 挂载。
3. 在最近任务显示时获取 SurfaceFlinger dump，确认 Alive 的最终 parent 是否是对应 `Wallpaper BBQ wrapper`，并检查 `MiOutput PassBlur` 来源。
4. 复核画面裁剪、缩放、位置以及桌面和锁屏行为。只有层级和实际模糊效果均经设备验证后，才能判断修复成功。

ROM 解包仅用于只读分析；没有授权刷机或修改系统镜像。