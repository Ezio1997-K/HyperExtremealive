# Xiaomi 17 Max / HyperOS 3 最近任务模糊兼容记录

## 目标与基线

- 设备：Xiaomi 17 Max（byron），HyperOS 3.0.308.0.WAFCNXM，Android 16 / SDK 36。
- 应用基线：HyperExtreme Alive 1.2，versionCode `1200001`，2026-12-06 发布。
- 目标：修复打开最近任务时，模糊背景仍显著采样原壁纸而非只呈现 Alive 动态壁纸的问题。
- 修改范围：用户 fork `Ezio1997-K/HyperExtremealive` 的独立分支 `fix/miui-recents-blur-byron`。不得直接推送上游 `XTG-xtg/HyperExtremealive` 或 fork 的 `main`。

## 已确认的证据

1. 2026-12-12 00:56 左右的 SurfaceFlinger dump 显示，桌面 Alive 根层 `he-adyn-desk#84497` 与 `Wallpaper BBQ wrapper#84492` 是 sibling；锁屏 Alive 层与锁屏 BBQ wrapper 也为 sibling。Alive 尚未处于 wrapper 子树中。
2. 同一 dump 的 `MiOutput PassBlur size:3` 列出原壁纸 BBQ wrapper、Alive BBQ layer、Launcher。故不能说模糊 pass“只采原壁纸”；原壁纸仍是一个输入来源，而输入列表本身不足以推断最终像素的具体混合权重。
3. 筛选日志显示 renderer 已运行（variant 1、此前累计提交 29,147 帧、错误 0）。初次 `viaBbq=true` 只说明 transaction 调用未抛异常，不证明 SurfaceFlinger 最终层级确实改变或持续保持。
4. AOD/壁纸层刷新附近，MIUI BBQ getter 对桌面和锁屏 parent 返回 invalid SurfaceControl；后续挂载回退为普通 wallpaper leash（`viaBbq=false`）。ROM 只读分析表明 getter 转发到 wallpaper service 当前 listener 提供的 SurfaceControl；这支持其有效期与 listener 生命周期相关的解释，但尚不能断言唯一根因。

## 本分支修复与构建状态

- 修复提交：[`c45a50b46ac05485a3e42ce62d2a0cf8d5fdee91`](https://github.com/Ezio1997-K/HyperExtremealive/commit/c45a50b46ac05485a3e42ce62d2a0cf8d5fdee91)。
- 代码：`app/src/main/java/com/frederic22/hyperextreme/hook/alivedynamic/AliveDynamicRenderer.kt`。
- 改动：BBQ parent 暂时失效时进行短 backoff 后恢复 probe/reparent；曾取到有效 BBQ parent 的设备之后以最高约 30 秒间隔低频重试；renderer 停止时取消重试；挂载签名记录实际使用的 parent，避免失败回退被误记为 BBQ 挂载成功。
- 本地 `:app:compileReleaseKotlin` 与 `git diff --check` 通过。GitHub Actions [run 48832158203](https://github.com/Ezio1997-K/HyperExtremealive/actions/runs/48832158203) 成功完成 `:app:assembleRelease`。
- 构建 APK 属性：package `com.xtg.hyperextremealive`；versionName `1.2`；versionCode `1200001`；大小 `154,364,372` bytes；SHA-256 `bde70bb52986bca93dbb02961c05b9bff22493f04ccc179c9b4e33fcdc57ed12`。为 Android Debug 签名，证书 SHA-256 `d10d353a4be376c2ec54570254dc886ddb56e64198bf4209fe07cb870f33de2b`。
- 该候选 APK 与之前诊断 APK 的证书不同，不能覆盖安装；卸载旧调试 APK 会清除应用本地设置/数据。用户报告 ADB 安装曾返回 `INSTALL_FAILED_USER_RESTRICTED: Install canceled by user`，随后已手动安装候选 APK并用它采集下方 dump。用户在 01:38:30 执行 `adb uninstall com.xtg.hyperextremealive` 返回 `Success`；因此目前应用已卸载且本地数据已清除。候选包和旧诊断包的 versionName/versionCode 都是 1.2/1200001，仅凭版本号不能区分。

## 最新 dump（2026-12-12 01:35:47）

- 新 SurfaceFlinger dump 的 `Current time` 为 `12-12-01:35:47`。Layer Hierarchy 显示桌面 `he-adyn-desk#85366` / `[BBQ] he-adyn-desk#85366#85367` 仍在 WallpaperWindowToken 下，和 `Wallpaper BBQ wrapper#84492` 分别位于 wallpaper service layer `ImageWallpaper#84491` 下，是 sibling，而不是 Alive 挂到 wrapper 子层。
- 锁屏 Alive 层与 `Wallpaper BBQ wrapper-lock#84489` 也仍为 sibling（锁屏层当前不可见）。桌面 Alive layer 有 buffer，Composition list 显示 `frame=8566`，说明该层有内容；用户确认采集该 dump 前已手动安装候选 APK，因此该 dump 是候选版本运行时的测试结果。
- `MiOutput PassBlur size:3` 明列 `Wallpaper BBQ wrapper#84492`、`[BBQ] he-adyn-desk#85366#85367` 和 Launcher。因此原壁纸仍是模糊 pass 的独立输入，Alive 也同时列为输入；dump 不能推断其最终混合权重。
- 随附的 `alive-bbq.log` 文件大小为 0 字节，没有任何 `ALIVE_DYN` / `BBQ_DIAG` 信息；不能从它判断恢复重试是否执行、MIUI getter 是否重新有效或 transaction 是否以 `viaBbq=true` 成功。
- 因为此 dump 是在手动安装候选 APK 后采集，它证明该次候选版本测试时 SurfaceFlinger 的最终层级仍未达到预期；但空日志无法确认重试路径执行细节，因此不能仅凭本次材料定位补丁未能 reparent 的具体原因。

## 当前结论与下一步

本提交针对“BBQ parent 在 wallpaper listener 刷新后失效且没有恢复”的路径。**候选 APK 已手动安装并完成一次设备侧采集，但 dump 显示 Alive 仍未成为 BBQ wrapper 子层，因此修复尚未成功验证；空日志无法说明恢复重试为何未产生目标层级。** 用户随后卸载应用；若继续排查，需重新安装候选包并在复现前确保日志采集命令能保存非空内容。无需为了重复收集而重抓同一时段的 dump。

后续步骤：

1. 如要继续排查，用 Windows CMD 重新安装候选 APK，解锁手机并接受 HyperOS 的 USB 安装确认；只有 `adb install` 返回 `Success` 才确认安装完成。此前卸载已清除应用本地设置/数据，需要重新启用 Alive 并选择主题。
2. 重新启用 Alive 动态壁纸，复现进入/退出 AOD 或壁纸刷新，再打开最近任务。
3. 重新抓取非空的 `ALIVE_DYN` / `BBQ_DIAG` logcat，检查 invalid parent 后是否重新获得有效 BBQ parent、是否实际以 `viaBbq=true` 挂载。
4. 在最近任务显示时获取 SurfaceFlinger dump，确认 Alive 的最终 parent 是否是对应 `Wallpaper BBQ wrapper`，并检查 `MiOutput PassBlur` 来源。
5. 复核画面裁剪、缩放、位置以及桌面和锁屏行为。只有父子层级与实际模糊效果均经设备验证后，才能判断修复成功。

ROM 解包仅用于只读分析；没有授权刷机或修改系统镜像。
