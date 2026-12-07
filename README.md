# ☀️ Fullsun SunLink (晴连) — 轻量级零延迟 Windows 远程控制套件

<p align="left">
  <img src="./v3.0-sunlink/sunlink-icon.png" width="96" alt="Fullsun SunLink Icon" />
</p>

**Fullsun** 旗下个人多设备远程控制工具库，仓库内平行整理为两个版本目录：

- **[`v3.0-sunlink/`](./v3.0-sunlink)（推荐 · 零延迟旗舰版 v3.2）**：Windows 单文件托盘端（`SunLink-Host.exe`，静态内嵌 `libx264 zerolatency` 0缓冲 60帧编码 + `SIMD libturbojpeg` 分块流 + `WASAPI` 按需音频 + `WDA` 防窥黑屏 + 安全同步熄屏防触碰自动锁屏 + 内置电脑控电脑控制台，零外部 DLL 依赖，待机内存仅 ~12–16 MB） + 原生安卓/平板 App（`SunLink.apk`，骁龙 `csd-0` 零重排硬件解码 + 实时性能诊断 HUD）。
  - 👉 **一键下载最新 v3.2 安装包**：前往右侧 **[Releases](../../releases/latest)** 直接下载 `SunLink-Host.exe` 与 `SunLink.apk`！
- **[`v1.1-web/`](./v1.1-web)（第一代 · Python 网页版 v1.1）**：基于 Python 3 + 浏览器打开即用的 PWA 网页版（含 `WinRemote-v1.1.zip`）。
