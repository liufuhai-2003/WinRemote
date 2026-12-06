import argparse
import asyncio
import ctypes
import sys
import threading

from aiohttp import web

from server.app import create_app
from server.auth import AuthManager
from server.config import DEFAULT_PORT, get_lan_ips, load_settings


def enable_dpi_awareness() -> None:
    """Ensure accurate screen capture and cursor coordinates on scaled Windows displays."""
    try:
        # Per-Monitor V2 DPI Awareness (-4)
        ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))
    except Exception:
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            try:
                ctypes.windll.user32.SetProcessDPIAware()
            except Exception:
                pass


def run_server_thread(
    app: web.Application,
    auth: AuthManager,
    host: str,
    port: int,
    stop_event: threading.Event,
) -> None:
    loop = asyncio.new_event_loop()
    asyncio.set_event_loop(loop)
    auth.bind_loop(loop)

    async def _serve() -> None:
        runner = web.AppRunner(app)
        await runner.setup()
        site = web.TCPSite(runner, host=host, port=port)
        await site.start()
        try:
            while not stop_event.is_set():
                await asyncio.sleep(0.25)
        finally:
            await runner.cleanup()

    try:
        loop.run_until_complete(_serve())
    finally:
        loop.close()


def main() -> None:
    enable_dpi_awareness()

    parser = argparse.ArgumentParser(description="WinRemote 局域网远程控制被控端")
    parser.add_argument("--port", type=int, default=0, help=f"监听端口 (默认 {DEFAULT_PORT})")
    parser.add_argument("--headless", action="store_true", help="无界面模式运行（用于测试或后台运行）")
    parser.add_argument(
        "--auto-approve",
        action="store_true",
        help="配合 --headless 使用，自动允许连接请求（仅限开发测试）",
    )
    args = parser.parse_args()

    settings = load_settings()
    port = args.port or int(settings.get("port", DEFAULT_PORT))
    host = str(settings.get("host", "0.0.0.0"))

    auth = AuthManager(auto_approve_headless=(args.headless and args.auto_approve))
    app = create_app(auth)

    print("=" * 56)
    print("WinRemote 远程控制被控端已启动")
    for ip in get_lan_ips():
        print(f"  手机/平板访问地址: http://{ip}:{port}")
    print("=" * 56)

    if args.headless:
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        auth.bind_loop(loop)
        web.run_app(app, host=host, port=port, print=None)
        return

    stop_event = threading.Event()
    server_thread = threading.Thread(
        target=run_server_thread,
        args=(app, auth, host, port, stop_event),
        daemon=True,
    )
    server_thread.start()

    from server.host_gui import HostGUI

    gui = HostGUI(auth=auth, port=port, on_close_callback=stop_event.set)
    try:
        gui.run()
    finally:
        stop_event.set()
        server_thread.join(timeout=2.0)


if __name__ == "__main__":
    if sys.platform != "win32":
        print("提示：WinRemote 被控端主要面向 Windows 系统。")
    main()
