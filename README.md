<p align="center">
  <img
    src="app/src/main/res/drawable-nodpi/cover.png"
    alt="HyperExtreme Alive"
    width="95%"
    style="height: auto;"
  >
</p>

<h1 align="center">HyperExtreme Alive</h1>

<p align="center">
  <a href="https://github.com/XTG-xtg/HyperExtremealive/releases">
    <img src="https://img.shields.io/github/v/release/XTG-xtg/HyperExtremealive?style=flat" alt="release">
  </a>
  <img src="https://img.shields.io/badge/Platform-Android%20(arm64--v8a)-blue?style=flat&logo=android" alt="platform">
  <img src="https://img.shields.io/badge/minSdk-33-red?style=flat" alt="minSdk">
  <img src="https://img.shields.io/badge/targetSdk-37-green?style=flat" alt="targetSdk">
  <a href="LICENSE">
    <img src="https://img.shields.io/badge/License-AGPL--3.0-yellow?style=flat" alt="license">
  </a>
</p>

## 简介

**HyperExtreme Alive**（包名：`com.xtg.hyperextremealive`）是基于开源项目 [HyperExtreme](https://github.com/22Frederic/HyperExtreme)（同步至 1.1 Beta2 架构）二次开发的 HyperOS 锁屏与动态壁纸美化扩展分支。

在完整继承上游 HyperExtreme 1.1 Beta2 底层框架、全新 Miuix 0.9.5 界面与精简作用域体系的基础上，本分支扩展集成了全量 **Alive 照片（含纯程序化玻璃纹理）/ Infinity / Alive 动态** 以及独立引擎驱动的 **Vivo 闪卡 & 液态壁纸** 链路。

- **模块发布渠道**：[GitHub Releases](https://github.com/XTG-xtg/HyperExtremealive/releases)
- **分支维护**：年华虚度（XTG-xtg）— [GitHub](https://github.com/XTG-xtg/HyperExtremealive) / [酷安](https://www.coolapk.com/u/44199044)

---

## 功能特性

### 继承自上游 HyperExtreme 1.1 Beta2
- **空间壁纸 & 光栅壁纸（含视频光栅）**：支持空间景深渲染、图片/视频光栅壁纸与视频景深（LSPosed 模式），图片与视频光栅均支持免 Root 系统壁纸服务模式；
- **设置 / 更新页 LOGO 实时替换**：支持自定义系统设置与系统更新页 LOGO；
- **锁屏自定义增强与功耗优化**：锁屏景深支持、强制锁屏元素深浅模式、自定义主页背景与壁纸封面跟随、`ForegroundGate` 不可见自动停笔与传感器休眠；
- **全新 Miuix 0.9.5-rc03 界面**，兼容 HyperMusicCover 音乐锁屏封面避让。

### 本分支扩展壁纸链路
- **Alive 照片（6 款样式 + 3 档纯程序化玻璃纹理）**：在上游启航 / 留光基础上扩展明月、门扉、群山、星海 4 款遮罩样式，支持直纹 / 曲纹 / 磨砂三档纯程序化玻璃纹理与三态实时预览；
- **Infinity 无限壁纸（20 款全量样式）**：涵盖经典 / Note 8 / Polygon 系列，支持息屏曝光调节、桌面滚动桥与音乐锁屏避让；
- **Alive 动态壁纸（36 款全量样式）**：涵盖 Cosmic、Bubble、Flyme 视频、SoundViz、Gradient、Stereo 等动态主题；
- **Vivo 闪卡 & 液态壁纸（独立 `:vivo_wallpaper` 进程）**：
  - **闪卡壁纸**：5 款原版光效 + 15 种光斑图案 + 4 档蒙版范围；
  - **液态壁纸**：4 款原版流体/折射样式 + 4 档折射强度 + 锁屏景深前景叠加 + 选区轻点交互防误触双击息屏。

---

## 安装与使用说明

1. **首次安装 / 从旧分支升级**：
   - 本分支使用独立包名 `com.xtg.hyperextremealive`。如曾安装旧版模块（如 `com.frederic22.hyperextreme`），请先在 LSPosed 中取消勾选并卸载旧版，再安装本模块，避免系统属性与壁纸服务冲突。
2. **LSPosed 作用域配置**：
   - 核心壁纸与锁屏功能勾选以下 4 个推荐作用域即可，**无需勾选系统桌面（`com.miui.home`）**：
     - `com.android.systemui`
     - `com.miui.aod`
     - `com.miui.miwallpaper`
     - `com.xiaomi.aicr`
   - 如需使用「设置 / 更新页 LOGO 实时替换」，额外勾选：
     - `com.android.settings`
     - `com.android.updater`
   - 勾选或更新模块后，请重启一次 `com.android.systemui`。
3. **息屏过渡提示**：
   - 如需体验 Alive 壁纸从桌面直接熄屏的联动过渡动画，请在系统「息屏与锁屏」中开启息屏显示，并将息屏样式设为「与锁屏一致」（全屏息屏）。
4. **兼容性说明**：
   - 需 LSPosed 的壁纸与锁屏功能主要面向 **HyperOS（Android 13+ / arm64-v8a）**；第三方深度魔改 ROM 或同作用域其他模块可能存在冲突，反馈问题前请先排查模块冲突。
   - 请仅从本仓库 [GitHub Releases](https://github.com/XTG-xtg/HyperExtremealive/releases) 下载安装包并核对 `SHA256SUMS.txt`。

---

## 从源码构建

```bash
# 如需使用自定义发布签名，可参考 keystore.properties.example 创建 keystore.properties
./gradlew :app:assembleRelease
```

---

## 致谢与开源许可

本项目遵循 **[AGPL-3.0](LICENSE)** 开源协议，特此向以下上游原作与开源项目致谢：

- **HyperExtreme**（原作）— [@Frederic22](https://github.com/22Frederic)（[GitHub](https://github.com/22Frederic/HyperExtreme) / [酷安](https://www.coolapk.com/u/3268364) / [哔哩哔哩](https://space.bilibili.com/204757951)）
- **HyperAlive** — [@AXLES](https://github.com/Askt-clot)（[GitHub](https://github.com/Askt-clot/HyperAlive) / [酷安](https://www.coolapk.com/u/39588100)）
- **OpenAlive** — [@下北沢最速傳說](https://github.com/Maga-King)（[GitHub](https://github.com/Maga-King/OpenAlive) / [酷安](https://www.coolapk.com/u/24655132)）
- **FadeCraft 熄屏幻术** — @7513（[GitHub](https://github.com/Xposed-Modules-Repo/io.github.lubenjian88.fadecraft)）

其余依赖库与第三方开源许可清单（miuix、libxposed API、ONNX Runtime、Depth Anything V2 Small、PatchMatch 等）详见模块内 **关于 → 第三方许可证**。
