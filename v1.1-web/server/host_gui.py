import ctypes
import os
import time
import tkinter as tk
from tkinter import messagebox, ttk
from typing import Callable, Optional

import psutil

from .auth import AuthManager, PendingRequest
from .config import get_lan_ips


def _is_admin() -> bool:
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


class HostGUI:
    """Windows Host Control Panel for managing connections, approvals, and trusted devices."""

    def __init__(
        self,
        auth: AuthManager,
        port: int,
        on_close_callback: Optional[Callable[[], None]] = None,
    ) -> None:
        self.auth = auth
        self.port = port
        self.on_close_callback = on_close_callback

        self.root = tk.Tk()
        self.root.title("WinRemote 电脑被控端")
        self.root.geometry("680x540")
        self.root.minsize(620, 480)
        self.root.configure(bg="#0f172a")

        self._setup_styles()
        self._build_ui()

        self.auth.set_callbacks(
            on_approval_request=self._on_approval_from_bg,
            on_state_change=self._on_state_change_from_bg,
        )

        self.root.protocol("WM_DELETE_WINDOW", self._handle_close)
        self._refresh_lists()
        self._schedule_periodic_refresh()

    def _setup_styles(self) -> None:
        style = ttk.Style()
        try:
            style.theme_use("clam")
        except Exception:
            pass
        style.configure("TNotebook", background="#0f172a", borderwidth=0)
        style.configure(
            "TNotebook.Tab",
            background="#1e293b",
            foreground="#cbd5e1",
            padding=(14, 8),
            font=("Microsoft YaHei UI", 10),
        )
        style.map(
            "TNotebook.Tab",
            background=[("selected", "#2563eb")],
            foreground=[("selected", "#ffffff")],
        )
        style.configure(
            "Treeview",
            background="#1e293b",
            foreground="#f1f5f9",
            fieldbackground="#1e293b",
            rowheight=30,
            font=("Microsoft YaHei UI", 9),
        )
        style.configure(
            "Treeview.Heading",
            background="#334155",
            foreground="#f8fafc",
            font=("Microsoft YaHei UI", 9, "bold"),
        )

    def _build_ui(self) -> None:
        # Header
        header = tk.Frame(self.root, bg="#1e293b", padx=18, pady=14)
        header.pack(fill="x")

        title_row = tk.Frame(header, bg="#1e293b")
        title_row.pack(fill="x")
        tk.Label(
            title_row,
            text="WinRemote 远程控制 · 被控端运行中",
            fg="#f8fafc",
            bg="#1e293b",
            font=("Microsoft YaHei UI", 13, "bold"),
        ).pack(side="left")

        is_admin = _is_admin()
        status_text = "● 管理员模式（支持截图与系统窗口）" if is_admin else "● 普通模式（截图/管理员窗口请用 start_admin.bat）"
        status_color = "#4ade80" if is_admin else "#fbbf24"
        tk.Label(
            title_row,
            text=status_text,
            fg=status_color,
            bg="#1e293b",
            font=("Microsoft YaHei UI", 9, "bold"),
        ).pack(side="right")

        # LAN URL box
        url_frame = tk.Frame(header, bg="#0f172a", padx=12, pady=10)
        url_frame.pack(fill="x", pady=(10, 0))

        tk.Label(
            url_frame,
            text="在手机或平板浏览器中打开以下地址（需在同一 Wi-Fi 或手机热点下）：",
            fg="#94a3b8",
            bg="#0f172a",
            font=("Microsoft YaHei UI", 9),
        ).pack(anchor="w")

        self.urls_container = tk.Frame(url_frame, bg="#0f172a")
        self.urls_container.pack(fill="x", pady=(6, 0))
        self._render_urls()

        # Notebook tabs
        notebook = ttk.Notebook(self.root)
        notebook.pack(fill="both", expand=True, padx=14, pady=12)

        # Tab 1: Trusted Devices
        tab_trusted = tk.Frame(notebook, bg="#0f172a")
        notebook.add(tab_trusted, text="已信任设备 (免确认直连)")

        self.trusted_tree = ttk.Treeview(
            tab_trusted,
            columns=("name", "ip", "last_seen"),
            show="headings",
            selectmode="browse",
        )
        self.trusted_tree.heading("name", text="设备名称")
        self.trusted_tree.heading("ip", text="最近 IP")
        self.trusted_tree.heading("last_seen", text="最近连接时间")
        self.trusted_tree.column("name", width=220)
        self.trusted_tree.column("ip", width=140)
        self.trusted_tree.column("last_seen", width=180)
        self.trusted_tree.pack(fill="both", expand=True, pady=(8, 8))

        trusted_btns = tk.Frame(tab_trusted, bg="#0f172a")
        trusted_btns.pack(fill="x")
        tk.Button(
            trusted_btns,
            text="取消选中设备的信任",
            command=self._revoke_selected,
            bg="#dc2626",
            fg="#ffffff",
            activebackground="#b91c1c",
            activeforeground="#ffffff",
            relief="flat",
            padx=14,
            pady=6,
            font=("Microsoft YaHei UI", 9),
            cursor="hand2",
        ).pack(side="left")

        tk.Label(
            trusted_btns,
            text="取消信任后，该设备会立即断开，下次连接需重新确认。",
            fg="#94a3b8",
            bg="#0f172a",
            font=("Microsoft YaHei UI", 9),
        ).pack(side="left", padx=12)

        # Tab 2: Active Sessions
        tab_active = tk.Frame(notebook, bg="#0f172a")
        notebook.add(tab_active, text="当前在线连接")

        self.active_tree = ttk.Treeview(
            tab_active,
            columns=("name", "ip", "trusted", "connected"),
            show="headings",
            selectmode="browse",
        )
        self.active_tree.heading("name", text="设备名称")
        self.active_tree.heading("ip", text="IP 地址")
        self.active_tree.heading("trusted", text="信任状态")
        self.active_tree.heading("connected", text="连接时间")
        self.active_tree.column("name", width=190)
        self.active_tree.column("ip", width=130)
        self.active_tree.column("trusted", width=100)
        self.active_tree.column("connected", width=160)
        self.active_tree.pack(fill="both", expand=True, pady=(8, 8))

        active_btns = tk.Frame(tab_active, bg="#0f172a")
        active_btns.pack(fill="x")
        tk.Button(
            active_btns,
            text="断开选中连接",
            command=self._disconnect_selected,
            bg="#ea580c",
            fg="#ffffff",
            activebackground="#c2410c",
            activeforeground="#ffffff",
            relief="flat",
            padx=14,
            pady=6,
            font=("Microsoft YaHei UI", 9),
            cursor="hand2",
        ).pack(side="left")

        # Footer
        footer = tk.Frame(self.root, bg="#0f172a", padx=14, pady=6)
        footer.pack(fill="x")
        self.mem_label = tk.Label(
            footer,
            text="本程序内存占用：计算中... · 若手机打不开请放行防火墙",
            fg="#64748b",
            bg="#0f172a",
            font=("Microsoft YaHei UI", 8),
        )
        self.mem_label.pack(side="left")
        self._proc = psutil.Process(os.getpid())

        tk.Button(
            footer,
            text="刷新地址",
            command=self._render_urls,
            bg="#334155",
            fg="#f1f5f9",
            relief="flat",
            padx=10,
            pady=4,
            font=("Microsoft YaHei UI", 8),
            cursor="hand2",
        ).pack(side="right")

    def _render_urls(self) -> None:
        for child in self.urls_container.winfo_children():
            child.destroy()

        for ip in get_lan_ips():
            url = f"http://{ip}:{self.port}"
            row = tk.Frame(self.urls_container, bg="#0f172a")
            row.pack(fill="x", pady=2)

            tk.Label(
                row,
                text=url,
                fg="#38bdf8",
                bg="#0f172a",
                font=("Consolas", 12, "bold"),
            ).pack(side="left")

            tk.Button(
                row,
                text="复制地址",
                command=lambda u=url: self._copy_url(u),
                bg="#1d4ed8",
                fg="#ffffff",
                activebackground="#1e40af",
                activeforeground="#ffffff",
                relief="flat",
                padx=10,
                pady=2,
                font=("Microsoft YaHei UI", 8),
                cursor="hand2",
            ).pack(side="right")

    def _copy_url(self, url: str) -> None:
        self.root.clipboard_clear()
        self.root.clipboard_append(url)
        self.root.update()

    def _on_approval_from_bg(self, req: PendingRequest) -> None:
        self.root.after(0, lambda: self._show_approval_dialog(req))

    def _on_state_change_from_bg(self) -> None:
        self.root.after(0, self._refresh_lists)

    def _show_approval_dialog(self, req: PendingRequest) -> None:
        dlg = tk.Toplevel(self.root)
        dlg.title("新的远程连接请求")
        dlg.geometry("440x270")
        dlg.resizable(False, False)
        dlg.configure(bg="#1e293b")
        dlg.attributes("-topmost", True)
        dlg.lift()
        dlg.focus_force()

        tk.Label(
            dlg,
            text="有设备请求远程控制这台电脑",
            fg="#f8fafc",
            bg="#1e293b",
            font=("Microsoft YaHei UI", 12, "bold"),
        ).pack(anchor="w", padx=20, pady=(18, 10))

        info_box = tk.Frame(dlg, bg="#0f172a", padx=14, pady=12)
        info_box.pack(fill="x", padx=20)

        tk.Label(
            info_box,
            text=f"设备名称：{req.device_name}",
            fg="#e2e8f0",
            bg="#0f172a",
            font=("Microsoft YaHei UI", 10),
        ).pack(anchor="w", pady=2)

        tk.Label(
            info_box,
            text=f"来源 IP：{req.ip}",
            fg="#38bdf8",
            bg="#0f172a",
            font=("Consolas", 10),
        ).pack(anchor="w", pady=2)

        ua_short = (req.user_agent[:60] + "...") if len(req.user_agent) > 60 else req.user_agent
        tk.Label(
            info_box,
            text=f"客户端：{ua_short or '未知浏览器'}",
            fg="#94a3b8",
            bg="#0f172a",
            font=("Microsoft YaHei UI", 8),
        ).pack(anchor="w", pady=2)

        decided = {"done": False}

        def choose(allow: bool, trust: bool) -> None:
            if decided["done"]:
                return
            decided["done"] = True
            self.auth.resolve_request_threadsafe(req.request_id, allow=allow, trust=trust)
            dlg.destroy()

        btn_frame = tk.Frame(dlg, bg="#1e293b")
        btn_frame.pack(fill="x", padx=20, pady=(18, 14))

        tk.Button(
            btn_frame,
            text="允许并信任此设备",
            command=lambda: choose(True, True),
            bg="#16a34a",
            fg="#ffffff",
            activebackground="#15803d",
            activeforeground="#ffffff",
            relief="flat",
            padx=12,
            pady=8,
            font=("Microsoft YaHei UI", 9, "bold"),
            cursor="hand2",
        ).pack(side="left", expand=True, fill="x", padx=(0, 6))

        tk.Button(
            btn_frame,
            text="仅本次允许",
            command=lambda: choose(True, False),
            bg="#2563eb",
            fg="#ffffff",
            activebackground="#1d4ed8",
            activeforeground="#ffffff",
            relief="flat",
            padx=12,
            pady=8,
            font=("Microsoft YaHei UI", 9),
            cursor="hand2",
        ).pack(side="left", expand=True, fill="x", padx=6)

        tk.Button(
            btn_frame,
            text="拒绝",
            command=lambda: choose(False, False),
            bg="#dc2626",
            fg="#ffffff",
            activebackground="#b91c1c",
            activeforeground="#ffffff",
            relief="flat",
            padx=12,
            pady=8,
            font=("Microsoft YaHei UI", 9),
            cursor="hand2",
        ).pack(side="left", expand=True, fill="x", padx=(6, 0))

        dlg.protocol("WM_DELETE_WINDOW", lambda: choose(False, False))

    def _fmt_time(self, ts: float) -> str:
        if not ts:
            return "-"
        return time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(ts))

    def _refresh_lists(self) -> None:
        # Refresh trusted devices
        for item in self.trusted_tree.get_children():
            self.trusted_tree.delete(item)
        for dev in self.auth.list_trusted_devices():
            self.trusted_tree.insert(
                "",
                "end",
                iid=dev["device_id"],
                values=(dev["device_name"], dev["ip"], self._fmt_time(dev["last_seen"])),
            )

        # Refresh active sessions
        for item in self.active_tree.get_children():
            self.active_tree.delete(item)
        for sess in self.auth.list_active_sessions():
            self.active_tree.insert(
                "",
                "end",
                iid=sess["session_token"],
                values=(
                    sess["device_name"],
                    sess["ip"],
                    "已信任" if sess["trusted"] else "临时允许",
                    self._fmt_time(sess["connected_at"]),
                ),
            )

    def _schedule_periodic_refresh(self) -> None:
        try:
            rss_mb = self._proc.memory_info().rss / (1024 * 1024)
            self.mem_label.config(
                text=f"本程序内存占用：{rss_mb:.1f} MB · 若手机打不开请放行 Windows 防火墙"
            )
        except Exception:
            pass
        self._refresh_lists()
        self.root.after(15000, self._schedule_periodic_refresh)

    def _revoke_selected(self) -> None:
        sel = self.trusted_tree.selection()
        if not sel:
            messagebox.showinfo("提示", "请先在列表中选择要取消信任的设备。")
            return
        dev_id = sel[0]
        self.auth.revoke_trusted_device_threadsafe(dev_id)

    def _disconnect_selected(self) -> None:
        sel = self.active_tree.selection()
        if not sel:
            messagebox.showinfo("提示", "请先在列表中选择要断开的连接。")
            return
        token = sel[0]
        self.auth.disconnect_session_threadsafe(token)

    def _handle_close(self) -> None:
        if self.on_close_callback:
            self.on_close_callback()
        self.root.destroy()

    def run(self) -> None:
        self.root.mainloop()
