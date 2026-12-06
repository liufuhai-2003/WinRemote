import os
import shutil
from pathlib import Path
from typing import Any, Dict, List

import psutil


def list_drives() -> List[Dict[str, Any]]:
    drives: List[Dict[str, Any]] = []
    for part in psutil.disk_partitions(all=False):
        try:
            usage = psutil.disk_usage(part.mountpoint)
            drives.append(
                {
                    "path": part.mountpoint,
                    "label": part.mountpoint.rstrip("\\"),
                    "fstype": part.fstype,
                    "total": usage.total,
                    "used": usage.used,
                    "free": usage.free,
                    "percent": usage.percent,
                }
            )
        except Exception:
            drives.append(
                {
                    "path": part.mountpoint,
                    "label": part.mountpoint.rstrip("\\"),
                    "fstype": part.fstype,
                    "total": 0,
                    "used": 0,
                    "free": 0,
                    "percent": 0,
                }
            )
    return drives


def list_directory(path_str: str) -> Dict[str, Any]:
    if not path_str:
        path_str = str(Path.home())

    target = Path(path_str)
    if not target.exists():
        raise FileNotFoundError(f"路径不存在: {path_str}")
    if not target.is_dir():
        raise NotADirectoryError(f"不是文件夹: {path_str}")

    items: List[Dict[str, Any]] = []
    with os.scandir(target) as it:
        for entry in it:
            try:
                st = entry.stat(follow_symlinks=False)
                is_dir = entry.is_dir(follow_symlinks=False)
                items.append(
                    {
                        "name": entry.name,
                        "path": entry.path,
                        "is_dir": is_dir,
                        "size": 0 if is_dir else st.st_size,
                        "mtime": st.st_mtime,
                    }
                )
            except PermissionError:
                continue
            except OSError:
                continue

    items.sort(key=lambda x: (not x["is_dir"], x["name"].lower()))

    parent = str(target.parent) if target.parent != target else ""
    return {
        "path": str(target),
        "parent": parent,
        "items": items,
    }


def make_directory(parent_dir: str, name: str) -> str:
    clean = name.strip().replace("/", "").replace("\\", "")
    if not clean or clean in (".", ".."):
        raise ValueError("文件夹名称无效")
    target = Path(parent_dir) / clean
    target.mkdir(parents=True, exist_ok=False)
    return str(target)


def rename_item(path_str: str, new_name: str) -> str:
    clean = new_name.strip().replace("/", "").replace("\\", "")
    if not clean or clean in (".", ".."):
        raise ValueError("新名称无效")
    src = Path(path_str)
    if not src.exists():
        raise FileNotFoundError("目标不存在")
    dst = src.parent / clean
    src.rename(dst)
    return str(dst)


def delete_item(path_str: str) -> None:
    target = Path(path_str)
    if not target.exists():
        raise FileNotFoundError("目标不存在")
    # Protect drive roots from accidental deletion
    if target.parent == target:
        raise ValueError("不能删除磁盘根目录")
    if target.is_dir():
        shutil.rmtree(target)
    else:
        target.unlink()
