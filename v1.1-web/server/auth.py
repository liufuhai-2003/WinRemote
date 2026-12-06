import asyncio
import hmac
import secrets
import time
import uuid
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, List, Optional, Set

from .config import load_trusted_devices, save_trusted_devices


@dataclass
class PendingRequest:
    request_id: str
    device_id: str
    device_name: str
    ip: str
    user_agent: str
    created_at: float
    status: str = "pending"  # pending | approved | denied | expired
    trusted: bool = False
    session_token: Optional[str] = None
    device_token: Optional[str] = None
    event: asyncio.Event = field(default_factory=asyncio.Event)


@dataclass
class ActiveSession:
    session_token: str
    device_id: str
    device_name: str
    ip: str
    trusted: bool
    connected_at: float
    last_seen: float
    websockets: Set[Any] = field(default_factory=set)


class AuthManager:
    """Manages trusted devices, pending host approvals, and active sessions."""

    def __init__(self, auto_approve_headless: bool = False) -> None:
        self._trusted: Dict[str, Dict[str, Any]] = load_trusted_devices()
        self._pending: Dict[str, PendingRequest] = {}
        self._sessions: Dict[str, ActiveSession] = {}
        self._auto_approve_headless = auto_approve_headless
        self._approval_callback: Optional[Callable[[PendingRequest], None]] = None
        self._state_change_callback: Optional[Callable[[], None]] = None
        self._loop: Optional[asyncio.AbstractEventLoop] = None

    def bind_loop(self, loop: asyncio.AbstractEventLoop) -> None:
        self._loop = loop

    def set_callbacks(
        self,
        on_approval_request: Optional[Callable[[PendingRequest], None]] = None,
        on_state_change: Optional[Callable[[], None]] = None,
    ) -> None:
        self._approval_callback = on_approval_request
        self._state_change_callback = on_state_change

    def _notify_state_change(self) -> None:
        if self._state_change_callback:
            try:
                self._state_change_callback()
            except Exception:
                pass

    # --- Trusted devices ---

    def list_trusted_devices(self) -> List[Dict[str, Any]]:
        result = []
        for dev_id, info in self._trusted.items():
            result.append(
                {
                    "device_id": dev_id,
                    "device_name": info.get("device_name", "未命名设备"),
                    "ip": info.get("last_ip", ""),
                    "trusted_at": info.get("trusted_at", 0),
                    "last_seen": info.get("last_seen", 0),
                }
            )
        result.sort(key=lambda x: x.get("last_seen", 0), reverse=True)
        return result

    def is_trusted(self, device_id: str, device_token: Optional[str]) -> bool:
        if not device_id or not device_token:
            return False
        rec = self._trusted.get(device_id)
        if not rec:
            return False
        stored_token = rec.get("device_token", "")
        if not stored_token:
            return False
        return hmac.compare_digest(str(stored_token), str(device_token))

    def _create_session(
        self, device_id: str, device_name: str, ip: str, trusted: bool
    ) -> ActiveSession:
        token = secrets.token_urlsafe(32)
        now = time.time()
        session = ActiveSession(
            session_token=token,
            device_id=device_id,
            device_name=device_name,
            ip=ip,
            trusted=trusted,
            connected_at=now,
            last_seen=now,
        )
        self._sessions[token] = session
        self._notify_state_change()
        return session

    def prune_stale(self) -> None:
        """Remove expired pending requests and long-idle disconnected sessions to keep RAM tiny."""
        now = time.time()
        expired_reqs = [
            rid
            for rid, req in self._pending.items()
            if (req.status != "pending" and now - req.created_at > 180)
            or (req.status == "pending" and now - req.created_at > 300)
        ]
        for rid in expired_reqs:
            self._pending.pop(rid, None)

        stale_sessions = [
            tok
            for tok, sess in self._sessions.items()
            if not sess.websockets and (now - sess.last_seen > 86400)
        ]
        for tok in stale_sessions:
            self._sessions.pop(tok, None)

    async def close_all_sessions(self) -> None:
        """Gracefully close all active WebSockets during server shutdown."""
        for sess in list(self._sessions.values()):
            for ws in list(sess.websockets):
                try:
                    await ws.close(code=1001, message=b"Server shutting down")
                except Exception:
                    pass
        self._sessions.clear()

    def request_connect(
        self,
        device_id: str,
        device_name: str,
        ip: str,
        user_agent: str,
        device_token: Optional[str] = None,
    ) -> Dict[str, Any]:
        self.prune_stale()
        # 1. If device is already trusted and token matches -> instant approval
        if self.is_trusted(device_id, device_token):
            rec = self._trusted[device_id]
            rec["last_seen"] = time.time()
            rec["last_ip"] = ip
            if device_name:
                rec["device_name"] = device_name
            save_trusted_devices(self._trusted)

            session = self._create_session(device_id, rec["device_name"], ip, trusted=True)
            return {
                "status": "approved",
                "trusted": True,
                "session_token": session.session_token,
                "device_token": rec["device_token"],
            }

        # 2. If running in headless auto-approve test mode
        if self._auto_approve_headless:
            session = self._create_session(device_id, device_name or "TestDevice", ip, trusted=False)
            return {
                "status": "approved",
                "trusted": False,
                "session_token": session.session_token,
            }

        # 3. Check if there's already an active pending request for this device_id
        for req in list(self._pending.values()):
            if req.device_id == device_id and req.status == "pending":
                if time.time() - req.created_at < 120:
                    return {
                        "status": "pending",
                        "request_id": req.request_id,
                    }
                else:
                    req.status = "expired"
                    req.event.set()

        # 4. Create new pending request and notify Windows host GUI
        req_id = uuid.uuid4().hex
        req = PendingRequest(
            request_id=req_id,
            device_id=device_id,
            device_name=device_name or "未知设备",
            ip=ip,
            user_agent=user_agent,
            created_at=time.time(),
        )
        self._pending[req_id] = req

        if self._approval_callback:
            try:
                self._approval_callback(req)
            except Exception:
                pass
        self._notify_state_change()

        return {
            "status": "pending",
            "request_id": req_id,
        }

    def resolve_request_threadsafe(
        self, request_id: str, allow: bool, trust: bool = False
    ) -> None:
        """Called from the Tkinter GUI thread to approve/trust/deny a request."""
        if self._loop and self._loop.is_running():
            self._loop.call_soon_threadsafe(self._resolve_request, request_id, allow, trust)
        else:
            self._resolve_request(request_id, allow, trust)

    def _resolve_request(self, request_id: str, allow: bool, trust: bool = False) -> None:
        req = self._pending.get(request_id)
        if not req or req.status != "pending":
            return

        if not allow:
            req.status = "denied"
            req.event.set()
            self._notify_state_change()
            return

        device_token: Optional[str] = None
        if trust:
            device_token = secrets.token_urlsafe(32)
            now = time.time()
            self._trusted[req.device_id] = {
                "device_name": req.device_name,
                "device_token": device_token,
                "trusted_at": now,
                "last_seen": now,
                "last_ip": req.ip,
            }
            save_trusted_devices(self._trusted)

        session = self._create_session(req.device_id, req.device_name, req.ip, trusted=trust)
        req.status = "approved"
        req.trusted = trust
        req.session_token = session.session_token
        req.device_token = device_token
        req.event.set()
        self._notify_state_change()

    async def wait_for_request(self, request_id: str, timeout: float = 25.0) -> Dict[str, Any]:
        req = self._pending.get(request_id)
        if not req:
            return {"status": "not_found"}

        if req.status == "pending":
            if time.time() - req.created_at > 120:
                req.status = "expired"
                req.event.set()
            else:
                try:
                    await asyncio.wait_for(req.event.wait(), timeout=timeout)
                except asyncio.TimeoutError:
                    return {"status": "pending", "request_id": request_id}

        result: Dict[str, Any] = {
            "status": req.status,
            "trusted": req.trusted,
        }
        if req.status == "approved":
            result["session_token"] = req.session_token
            if req.device_token:
                result["device_token"] = req.device_token
        return result

    # --- Sessions ---

    def validate_session(self, token: Optional[str]) -> Optional[ActiveSession]:
        if not token:
            return None
        session = self._sessions.get(token)
        if session:
            session.last_seen = time.time()
        return session

    def register_ws(self, token: str, ws: Any) -> None:
        session = self._sessions.get(token)
        if session:
            session.websockets.add(ws)

    def unregister_ws(self, token: str, ws: Any) -> None:
        session = self._sessions.get(token)
        if session:
            session.websockets.discard(ws)

    def list_active_sessions(self) -> List[Dict[str, Any]]:
        result = []
        for s in self._sessions.values():
            result.append(
                {
                    "session_token": s.session_token,
                    "device_id": s.device_id,
                    "device_name": s.device_name,
                    "ip": s.ip,
                    "trusted": s.trusted,
                    "connected_at": s.connected_at,
                    "last_seen": s.last_seen,
                    "ws_count": len(s.websockets),
                }
            )
        result.sort(key=lambda x: x["connected_at"], reverse=True)
        return result

    def revoke_trusted_device_threadsafe(self, device_id: str) -> None:
        if self._loop and self._loop.is_running():
            self._loop.call_soon_threadsafe(self._revoke_trusted_device, device_id)
        else:
            self._revoke_trusted_device(device_id)

    def _revoke_trusted_device(self, device_id: str) -> None:
        if device_id in self._trusted:
            del self._trusted[device_id]
            save_trusted_devices(self._trusted)
        # Also disconnect active sessions for this device
        to_remove = [t for t, s in self._sessions.items() if s.device_id == device_id]
        for token in to_remove:
            self._disconnect_session(token)
        self._notify_state_change()

    def disconnect_session_threadsafe(self, session_token: str) -> None:
        if self._loop and self._loop.is_running():
            self._loop.call_soon_threadsafe(self._disconnect_session, session_token)
        else:
            self._disconnect_session(session_token)

    def _disconnect_session(self, session_token: str) -> None:
        session = self._sessions.pop(session_token, None)
        if session:
            for ws in list(session.websockets):
                try:
                    asyncio.ensure_future(ws.close(code=4001, message=b"Disconnected by host"))
                except Exception:
                    pass
        self._notify_state_change()
