import asyncio
import ctypes
import gc
import json
import os
import platform
import socket
import time
from pathlib import Path
from typing import Any, Dict, Optional, Set

import psutil
from aiohttp import WSMsgType, web

from .auth import ActiveSession, AuthManager
from .clipboard import get_clipboard_text, set_clipboard_text
from .config import WEB_DIR, get_lan_ips
from .files import delete_item, list_directory, list_drives, make_directory, rename_item
from .input_ctrl import (
    mouse_button,
    mouse_wheel,
    move_mouse_abs,
    move_mouse_rel,
    release_all_inputs,
    send_hotkey,
    send_key,
    send_unicode_text,
)
from .screen import ScreenCapturer, list_monitors
from .terminal import RemoteTerminal


def is_running_as_admin() -> bool:
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


def _extract_token(request: web.Request) -> Optional[str]:
    token = request.headers.get("X-Session-Token")
    if not token:
        token = request.query.get("token")
    return token


def _require_session(request: web.Request, auth: AuthManager) -> ActiveSession:
    token = _extract_token(request)
    session = auth.validate_session(token)
    if not session:
        raise web.HTTPUnauthorized(
            text=json.dumps({"error": "未授权或会话已过期，请重新连接"}),
            content_type="application/json",
        )
    return session


def _client_ip(request: web.Request) -> str:
    xff = request.headers.get("X-Forwarded-For")
    if xff:
        return xff.split(",")[0].strip()
    return request.remote or "unknown"


@web.middleware
async def response_headers_middleware(request: web.Request, handler: Any) -> web.StreamResponse:
    if request.method == "OPTIONS":
        resp: web.StreamResponse = web.Response(status=204)
    else:
        resp = await handler(request)

    # CORS headers for future native App / WebView / public domain reverse proxy
    origin = request.headers.get("Origin")
    if origin:
        resp.headers["Access-Control-Allow-Origin"] = origin
        resp.headers["Access-Control-Allow-Headers"] = "Content-Type, X-Session-Token"
        resp.headers["Access-Control-Allow-Methods"] = "GET, POST, OPTIONS"
        resp.headers["Vary"] = "Origin"

    if request.path == "/" or request.path.startswith(("/js/", "/css/")):
        resp.headers["Cache-Control"] = "no-store, no-cache, must-revalidate, max-age=0"
        resp.headers["Pragma"] = "no-cache"
    return resp


def create_app(auth: AuthManager) -> web.Application:
    app = web.Application(
        client_max_size=1024 * 1024 * 1024,  # 1GB max body
        middlewares=[response_headers_middleware],
    )
    app["auth"] = auth
    active_terminals: Set[RemoteTerminal] = set()
    app["terminals"] = active_terminals

    async def on_shutdown(_app: web.Application) -> None:
        for term in list(active_terminals):
            try:
                await term.close()
            except Exception:
                pass
        active_terminals.clear()
        await auth.close_all_sessions()
        release_all_inputs()

    app.on_shutdown.append(on_shutdown)

    # --- Public & Auth Routes ---

    async def handle_index(_request: web.Request) -> web.StreamResponse:
        return web.FileResponse(WEB_DIR / "index.html")

    async def handle_public_info(_request: web.Request) -> web.Response:
        return web.json_response(
            {
                "hostname": socket.gethostname(),
                "os": f"{platform.system()} {platform.release()}",
                "version": "1.1.0",
                "protocol_version": 1,
                "is_admin": is_running_as_admin(),
                "capabilities": ["desktop", "files", "terminal", "clipboard", "trust_auth"],
            }
        )

    async def handle_auth_connect(request: web.Request) -> web.Response:
        try:
            body = await request.json()
        except Exception:
            return web.json_response({"error": "无效的请求体"}, status=400)

        device_id = str(body.get("device_id", "")).strip()
        device_name = str(body.get("device_name", "")).strip() or "移动设备"
        device_token = body.get("device_token")
        if not device_id:
            return web.json_response({"error": "缺少 device_id"}, status=400)

        res = auth.request_connect(
            device_id=device_id,
            device_name=device_name,
            ip=_client_ip(request),
            user_agent=request.headers.get("User-Agent", ""),
            device_token=device_token,
        )
        return web.json_response(res)

    async def handle_auth_status(request: web.Request) -> web.Response:
        req_id = request.match_info["request_id"]
        res = await auth.wait_for_request(req_id, timeout=25.0)
        return web.json_response(res)

    async def handle_auth_check(request: web.Request) -> web.Response:
        session = auth.validate_session(_extract_token(request))
        if not session:
            return web.json_response({"valid": False}, status=401)
        return web.json_response(
            {
                "valid": True,
                "device_name": session.device_name,
                "trusted": session.trusted,
                "hostname": socket.gethostname(),
            }
        )

    # --- System & Clipboard Routes ---

    async def handle_system_info(request: web.Request) -> web.Response:
        _require_session(request, auth)
        mem = psutil.virtual_memory()
        return web.json_response(
            {
                "hostname": socket.gethostname(),
                "os": f"{platform.system()} {platform.release()}",
                "cpu_percent": psutil.cpu_percent(interval=None),
                "mem_percent": mem.percent,
                "mem_used_gb": round(mem.used / (1024**3), 1),
                "mem_total_gb": round(mem.total / (1024**3), 1),
                "monitors": list_monitors(force_refresh=True),
                "lan_ips": get_lan_ips(),
                "is_admin": is_running_as_admin(),
            }
        )

    async def handle_clipboard_get(request: web.Request) -> web.Response:
        _require_session(request, auth)
        text = await asyncio.to_thread(get_clipboard_text)
        return web.json_response({"text": text})

    async def handle_clipboard_set(request: web.Request) -> web.Response:
        _require_session(request, auth)
        body = await request.json()
        text = str(body.get("text", ""))
        ok = await asyncio.to_thread(set_clipboard_text, text)
        return web.json_response({"ok": ok})

    # --- File Manager Routes ---

    async def handle_files_drives(request: web.Request) -> web.Response:
        _require_session(request, auth)
        drives = await asyncio.to_thread(list_drives)
        return web.json_response({"drives": drives, "home": str(Path.home())})

    async def handle_files_list(request: web.Request) -> web.Response:
        _require_session(request, auth)
        path_str = request.query.get("path", "")
        try:
            data = await asyncio.to_thread(list_directory, path_str)
            return web.json_response(data)
        except Exception as e:
            return web.json_response({"error": str(e)}, status=400)

    async def handle_files_download(request: web.Request) -> web.StreamResponse:
        _require_session(request, auth)
        path_str = request.query.get("path", "")
        target = Path(path_str)
        if not target.exists() or not target.is_file():
            return web.json_response({"error": "文件不存在"}, status=404)
        headers = {
            "Content-Disposition": f"attachment; filename*=UTF-8''{web.URL.build(path=target.name).raw_path.lstrip('/')}"
        }
        return web.FileResponse(target, headers=headers)

    async def handle_files_upload(request: web.Request) -> web.Response:
        _require_session(request, auth)
        dir_str = request.query.get("dir", "") or str(Path.home())
        dest_dir = Path(dir_str)
        if not dest_dir.exists() or not dest_dir.is_dir():
            return web.json_response({"error": "目标文件夹不存在"}, status=400)

        reader = await request.multipart()
        saved_files = []
        while True:
            part = await reader.next()
            if part is None:
                break
            if not part.filename:
                continue
            safe_name = os.path.basename(part.filename)
            if not safe_name:
                continue
            dest_path = dest_dir / safe_name
            size = 0
            with open(dest_path, "wb") as f:
                while True:
                    chunk = await part.read_chunk(65536)
                    if not chunk:
                        break
                    f.write(chunk)
                    size += len(chunk)
            saved_files.append({"name": safe_name, "path": str(dest_path), "size": size})

        return web.json_response({"uploaded": saved_files})

    async def handle_files_mkdir(request: web.Request) -> web.Response:
        _require_session(request, auth)
        body = await request.json()
        try:
            created = await asyncio.to_thread(
                make_directory, str(body.get("dir", "")), str(body.get("name", ""))
            )
            return web.json_response({"path": created})
        except Exception as e:
            return web.json_response({"error": str(e)}, status=400)

    async def handle_files_rename(request: web.Request) -> web.Response:
        _require_session(request, auth)
        body = await request.json()
        try:
            new_path = await asyncio.to_thread(
                rename_item, str(body.get("path", "")), str(body.get("new_name", ""))
            )
            return web.json_response({"path": new_path})
        except Exception as e:
            return web.json_response({"error": str(e)}, status=400)

    async def handle_files_delete(request: web.Request) -> web.Response:
        _require_session(request, auth)
        body = await request.json()
        try:
            await asyncio.to_thread(delete_item, str(body.get("path", "")))
            return web.json_response({"ok": True})
        except Exception as e:
            return web.json_response({"error": str(e)}, status=400)

    # --- Remote Desktop WebSocket ---

    async def handle_ws_desktop(request: web.Request) -> web.WebSocketResponse:
        token = _extract_token(request)
        session = auth.validate_session(token)
        if not session:
            raise web.HTTPUnauthorized()

        ws = web.WebSocketResponse(max_msg_size=16 * 1024 * 1024, heartbeat=15.0)
        await ws.prepare(request)
        auth.register_ws(session.session_token, ws)

        capturer = ScreenCapturer()
        cfg: Dict[str, Any] = {
            "monitor_id": 0,
            "scale": 0.75,
            "quality": 65,
            "fps": 15,
            "paused": False,
        }
        frame_ack = asyncio.Event()
        frame_ack.set()

        # Send initial monitor list
        await ws.send_json({"type": "monitors", "monitors": list_monitors(force_refresh=True)})

        async def stream_loop() -> None:
            last_ping = time.monotonic()
            try:
                while not ws.closed:
                    if cfg["paused"]:
                        now = time.monotonic()
                        if now - last_ping >= 5.0:
                            last_ping = now
                            try:
                                await ws.send_json({"type": "ping"})
                            except Exception:
                                break
                        await asyncio.sleep(0.25)
                        continue

                    t0 = time.perf_counter()
                    try:
                        frame = await asyncio.to_thread(
                            capturer.capture_jpeg,
                            cfg["monitor_id"],
                            cfg["scale"],
                            cfg["quality"],
                            True,
                            False,
                        )
                    except Exception as exc:
                        print(f"[desktop] capture error: {exc!r}", flush=True)
                        await asyncio.sleep(0.3)
                        continue

                    if ws.closed:
                        break

                    if frame is None:
                        # Static screen: skip JPEG send, emit lightweight keepalive ping
                        now = time.monotonic()
                        if now - last_ping >= 5.0:
                            last_ping = now
                            try:
                                await ws.send_json({"type": "ping"})
                            except Exception:
                                break
                    else:
                        jpeg_bytes, _w, _h = frame
                        try:
                            await asyncio.wait_for(frame_ack.wait(), timeout=0.6)
                        except asyncio.TimeoutError:
                            pass
                        frame_ack.clear()
                        try:
                            await ws.send_bytes(jpeg_bytes)
                            last_ping = time.monotonic()
                        except Exception:
                            break

                    interval = 1.0 / max(1, min(30, int(cfg["fps"])))
                    elapsed = time.perf_counter() - t0
                    if elapsed < interval:
                        await asyncio.sleep(interval - elapsed)
            except asyncio.CancelledError:
                pass

        streamer = asyncio.create_task(stream_loop())

        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                    except Exception:
                        continue
                    mtype = data.get("type")
                    try:
                        if mtype == "ack":
                            frame_ack.set()
                        elif mtype == "pong":
                            pass
                        elif mtype == "config":
                            if "monitor_id" in data:
                                cfg["monitor_id"] = int(data["monitor_id"])
                            if "scale" in data:
                                cfg["scale"] = float(data["scale"])
                            if "quality" in data:
                                cfg["quality"] = int(data["quality"])
                            if "fps" in data:
                                cfg["fps"] = int(data["fps"])
                            if "paused" in data:
                                cfg["paused"] = bool(data["paused"])
                            capturer.reset()
                            frame_ack.set()
                        elif mtype == "move_abs":
                            move_mouse_abs(
                                float(data.get("x", 0)),
                                float(data.get("y", 0)),
                                cfg["monitor_id"],
                            )
                        elif mtype == "move_rel":
                            move_mouse_rel(
                                int(data.get("dx", 0)),
                                int(data.get("dy", 0)),
                            )
                        elif mtype == "mouse_btn":
                            if "x" in data and "y" in data:
                                move_mouse_abs(
                                    float(data["x"]),
                                    float(data["y"]),
                                    cfg["monitor_id"],
                                )
                            mouse_button(
                                str(data.get("button", "left")),
                                str(data.get("action", "click")),
                            )
                        elif mtype == "wheel":
                            mouse_wheel(
                                int(data.get("dy", 0)),
                                int(data.get("dx", 0)),
                            )
                        elif mtype == "key":
                            send_key(
                                str(data.get("key", "")),
                                str(data.get("action", "press")),
                            )
                        elif mtype == "hotkey":
                            keys = data.get("keys", [])
                            if isinstance(keys, list):
                                print(f"[desktop] hotkey: {keys}", flush=True)
                                send_hotkey([str(k) for k in keys])
                        elif mtype == "text":
                            send_unicode_text(str(data.get("text", "")))
                        elif mtype == "release_all":
                            release_all_inputs()
                    except Exception as exc:
                        print(f"[desktop] input error ({mtype}): {exc!r}", flush=True)
                elif msg.type in (WSMsgType.ERROR, WSMsgType.CLOSE):
                    break
        finally:
            streamer.cancel()
            capturer.release()
            release_all_inputs()
            auth.unregister_ws(session.session_token, ws)
            gc.collect()

        return ws

    # --- Remote Terminal WebSocket ---

    async def handle_ws_terminal(request: web.Request) -> web.WebSocketResponse:
        token = _extract_token(request)
        session = auth.validate_session(token)
        if not session:
            raise web.HTTPUnauthorized()

        ws = web.WebSocketResponse(heartbeat=15.0)
        await ws.prepare(request)
        auth.register_ws(session.session_token, ws)

        shell_type = request.query.get("shell", "powershell")

        async def send_out(text: str) -> None:
            if not ws.closed:
                await ws.send_json({"type": "output", "data": text})

        term = RemoteTerminal(send_output=send_out, shell=shell_type)
        active_terminals.add(term)
        await term.start()

        try:
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        data = json.loads(msg.data)
                    except Exception:
                        continue
                    mtype = data.get("type")
                    if mtype == "input":
                        await term.write_command(str(data.get("data", "")))
                    elif mtype == "restart":
                        await term.restart(data.get("shell"))
                elif msg.type in (WSMsgType.ERROR, WSMsgType.CLOSE):
                    break
        finally:
            active_terminals.discard(term)
            await term.close()
            auth.unregister_ws(session.session_token, ws)

        return ws

    # Register routes
    app.router.add_get("/", handle_index)
    app.router.add_get("/api/info", handle_public_info)
    app.router.add_post("/api/auth/connect", handle_auth_connect)
    app.router.add_get("/api/auth/status/{request_id}", handle_auth_status)
    app.router.add_get("/api/auth/check", handle_auth_check)

    app.router.add_get("/api/system/info", handle_system_info)
    app.router.add_get("/api/clipboard", handle_clipboard_get)
    app.router.add_post("/api/clipboard", handle_clipboard_set)

    app.router.add_get("/api/files/drives", handle_files_drives)
    app.router.add_get("/api/files/list", handle_files_list)
    app.router.add_get("/api/files/download", handle_files_download)
    app.router.add_post("/api/files/upload", handle_files_upload)
    app.router.add_post("/api/files/mkdir", handle_files_mkdir)
    app.router.add_post("/api/files/rename", handle_files_rename)
    app.router.add_post("/api/files/delete", handle_files_delete)

    app.router.add_get("/ws/desktop", handle_ws_desktop)
    app.router.add_get("/ws/terminal", handle_ws_terminal)

    # Static assets
    app.router.add_static("/", WEB_DIR, show_index=False)

    return app
