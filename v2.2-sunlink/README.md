# ☀️ SunLink (晴连) v2.2 — by Fullsun

<p align="left">
  <img src="./sunlink-icon.png" width="108" alt="Fullsun SunLink Icon" />
</p>

**Fullsun** 旗下轻量级、低内存、高跟手度 Windows 远程控制套件（Go 单文件托盘电脑端 + 原生安卓/平板 App）。

## 核心亮点

- **品牌专属图标与极低内存**：全套图标资源不足 100 KB，电脑端 `SunLink-Host.exe` 空闲常驻仅约 **8~15 MB**，静默运行在右下角系统托盘。
- **超低延迟双通道推流**：**96×96 脏矩形增量画面流** + **5 字节独立实时光标流** + **双帧流水线**，在 SakuraFrp 10 Mbps 免费隧道下依然顺滑跟手。
- **原生平板 / 手机体验 (`SunLink.apk`)**：
  - 单行紧凑工具栏 + **沉浸式全屏切换**
  - **单/双光标一键切换** + 外接鼠标 1:1 直控
  - **外接实体键盘原生中文输入法支持** + **原生接管实体 `Esc` 键退出截图**
  - 多台电脑 / 多条线路卡片自由管理，自动兼容 SakuraFrp 自签名 HTTPS

## 快速使用

1. 前往仓库 **[Releases](../../releases)** 下载最新 **`SunLink-Host.exe`**（电脑端）与 **`SunLink.apk`**（安卓平板/手机端）。
2. 在电脑上双击运行 `SunLink-Host.exe`（右键右下角金色太阳托盘图标，可点「以管理员身份重启」并勾选「开机自动启动」）。
3. 在平板/手机安装 `SunLink.apk`，点击「+ 添加电脑」填入 SakuraFrp 地址（如 `https://frp-use.com:端口`）或局域网地址即可秒连。
