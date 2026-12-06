# WinRemote — 轻量级 Windows 远程控制套件

本仓库包含两个平行版本，按需选择使用：

- **[`v2/`](./v2)（推荐 · 最终主力版）**：Go 单文件常驻系统托盘电脑端（`WinRemote-Host.exe`，空闲内存仅 ~8–15 MB，96×96 分块增量低带宽推流） + 原生安卓/平板主控端（`WinRemote.apk`，支持多电脑列表、原生接管实体 `Esc` 键与外接鼠标）。
  - 👉 **直接下载编译好的安装包**：点击右侧 **[Releases](../../releases)** 即可一键下载 `WinRemote-Host.exe` 与 `WinRemote.apk`！
- **[`v1/`](./v1)（Python + 网页版）**：基于 Python 3 + 手机/平板浏览器打开即用的 PWA 网页版（含打包好的 `WinRemote-v1.1.zip`）。
