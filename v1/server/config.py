import json
import os
import socket
from pathlib import Path
from typing import Any, Dict, List

BASE_DIR = Path(__file__).resolve().parent.parent
DATA_DIR = BASE_DIR / "data"
TRUSTED_DEVICES_FILE = DATA_DIR / "trusted_devices.json"
SETTINGS_FILE = DATA_DIR / "settings.json"
WEB_DIR = BASE_DIR / "web"

DEFAULT_PORT = 8765


def ensure_data_dir() -> None:
    DATA_DIR.mkdir(parents=True, exist_ok=True)


def load_settings() -> Dict[str, Any]:
    ensure_data_dir()
    defaults = {
        "port": DEFAULT_PORT,
        "host": "0.0.0.0",
        "device_name": socket.gethostname(),
    }
    if SETTINGS_FILE.exists():
        try:
            with open(SETTINGS_FILE, "r", encoding="utf-8") as f:
                saved = json.load(f)
            defaults.update(saved)
        except Exception:
            pass
    return defaults


def save_settings(settings: Dict[str, Any]) -> None:
    ensure_data_dir()
    with open(SETTINGS_FILE, "w", encoding="utf-8") as f:
        json.dump(settings, f, ensure_ascii=False, indent=2)


def load_trusted_devices() -> Dict[str, Dict[str, Any]]:
    ensure_data_dir()
    if not TRUSTED_DEVICES_FILE.exists():
        return {}
    try:
        with open(TRUSTED_DEVICES_FILE, "r", encoding="utf-8") as f:
            data = json.load(f)
        if isinstance(data, dict):
            return data
    except Exception:
        pass
    return {}


def save_trusted_devices(devices: Dict[str, Dict[str, Any]]) -> None:
    ensure_data_dir()
    tmp_path = TRUSTED_DEVICES_FILE.with_suffix(".tmp")
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(devices, f, ensure_ascii=False, indent=2)
    os.replace(tmp_path, TRUSTED_DEVICES_FILE)


def get_lan_ips() -> List[str]:
    """Return a sorted list of likely LAN IPv4 addresses for this machine."""
    ips: List[str] = []
    try:
        import psutil

        for iface, addrs in psutil.net_if_addrs().items():
            low = iface.lower()
            # Skip obvious virtual/loopback adapters unless nothing else exists
            if any(k in low for k in ("loopback", "vethernet", "vmware", "virtualbox", "wsl")):
                continue
            for addr in addrs:
                if addr.family == socket.AF_INET:
                    ip = addr.address
                    if not ip.startswith("127.") and not ip.startswith("169.254."):
                        if ip not in ips:
                            ips.append(ip)
    except Exception:
        pass

    # Fallback via UDP socket trick (does not send packets)
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        primary = s.getsockname()[0]
        s.close()
        if primary and not primary.startswith("127."):
            if primary in ips:
                ips.remove(primary)
            ips.insert(0, primary)
    except Exception:
        pass

    if not ips:
        ips.append("127.0.0.1")
    return ips
