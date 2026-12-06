# WinRemote v1.1 — 轻量级 Windows 远程控制

面向个人多设备场景（1~2 台 Windows 电脑 + 平板 / 安卓手机）打造的低内存、高稳定远程控制工具。

## 核心特性

- **低内存与低负载设计**：
  - 截屏像素缓冲区与 JPEG 编码缓冲区全程复用，避免高频内存分配与 GC 抖动。
  - 画面和光标静止时自动跳过编码与推流（挂机 CPU 趋近 0%，流量趋近 0 KB/s）。
  - 客户端断开时立即释放截屏缓冲区并回收内存；服务关闭时自动清理所有子终端进程与连接。
  - 电脑端面板底部实时显示本程序内存占用（典型空闲约 35–55 MB）。
- **高可靠连接与自动恢复**：
  - WebSocket 双向心跳 + 静止期保活包 + 前端 14 秒看门狗检测。
  - 断网/切网（Wi-Fi ↔ 流量）自动指数退避重连，支持页面刷新无感恢复会话。
- **完整远程体验**：
  - **远程桌面**：多显示器切换、画质/缩放/帧率调节、外接鼠标 1:1 直控（移出画面自动交还平板控制）、中文输入法代理、手指触控板/直触双模式。
  - **文件管理**：多盘符浏览、多文件上传下载、新建/重命名/删除。
  - **远程终端**：实时交互式 `PowerShell` / `CMD`。
  - **剪贴板同步**：手机/平板与电脑双向文字互传。
  - **信任设备机制**：首次连接电脑端弹窗确认，支持永久信任（免确认直连）与随时撤销。

---

## 快速启动

### 方式 A：双击启动（推荐，管理员模式）
双击 `start_admin.bat`，在 Windows 权限弹窗中点「是」。支持正常控制截图工具、任务管理器及管理员权限窗口。

### 方式 B：无界面后台模式（极低内存）
```powershell
python main.py --headless
```

### 在另一台 Windows 电脑上首次部署

将整个 `remote-control` 文件夹复制到另一台已安装 Python 的 Windows 电脑后，首次使用前只需安装一次依赖包（装完以后不再需要）：

1. **方式一（推荐，最省事）**：打开 `remote-control` 文件夹，在资源管理器顶部地址栏输入 `cmd` 后按回车（或在文件夹空白处右键选择 **「在终端中打开」**），然后运行：
   ```powershell
   pip install -r requirements.txt
   ```
2. **方式二（任意位置打开命令行）**：直接写上 `requirements.txt` 的完整路径（路径含空格时加上双引号），例如：
   ```powershell
   pip install -r "D:\你的位置\remote-control\requirements.txt"
   ```

安装完成后，以后直接双击 `start_admin.bat` 即可运行。

---

## 为后续原生 App 与公网远程预留的能力

- **协议自发现**：`GET /api/info` 返回 `protocol_version`、`version`、`is_admin` 与 `capabilities` 清单，原生 Android / 平板 App 可直接对接现有 REST + WebSocket 协议（`/api/auth/*`、`/ws/desktop`、`/ws/terminal`、`/api/files/*`、`/api/clipboard`）。
- **公网穿透即插即用**：已内置 CORS、`X-Forwarded-For` 与 `wss://` 自动适配，后续接入 **Tailscale** 或 **Cloudflare Tunnel** 即可随时随地公网远程，无需改动核心代码。
