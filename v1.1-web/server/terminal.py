import asyncio
import os
import subprocess
from pathlib import Path
from typing import Awaitable, Callable, Optional


class RemoteTerminal:
    """Interactive Windows PowerShell / CMD process streamed over WebSocket."""

    def __init__(
        self,
        send_output: Callable[[str], Awaitable[None]],
        shell: str = "powershell",
        cwd: Optional[str] = None,
    ) -> None:
        self._send_output = send_output
        self._shell = shell.lower()
        self._cwd = cwd or str(Path.home())
        self._proc: Optional[asyncio.subprocess.Process] = None
        self._tasks: list[asyncio.Task] = []
        self._closed = False

    async def start(self) -> None:
        if self._shell == "cmd":
            cmd = ["cmd.exe", "/K", "chcp 65001 >nul"]
        else:
            cmd = [
                "powershell.exe",
                "-NoLogo",
                "-NoProfile",
                "-NoExit",
                "-Command",
                "[Console]::InputEncoding = [System.Text.Encoding]::UTF8; "
                "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8; "
                "$OutputEncoding = [System.Text.Encoding]::UTF8; "
                "Write-Host 'WinRemote PowerShell 已就绪。输入命令后按回车执行。' -ForegroundColor Cyan",
            ]

        creationflags = 0
        if os.name == "nt":
            creationflags = subprocess.CREATE_NO_WINDOW

        self._proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=self._cwd,
            creationflags=creationflags,
        )

        self._tasks = [
            asyncio.create_task(self._read_stream(self._proc.stdout)),
            asyncio.create_task(self._read_stream(self._proc.stderr)),
        ]

    async def _read_stream(self, stream: Optional[asyncio.StreamReader]) -> None:
        if stream is None:
            return
        try:
            while not self._closed:
                chunk = await stream.read(4096)
                if not chunk:
                    break
                text = chunk.decode("utf-8", errors="replace")
                await self._send_output(text)
        except asyncio.CancelledError:
            pass
        except Exception:
            pass

    async def write_command(self, text: str) -> None:
        if not self._proc or not self._proc.stdin or self._proc.returncode is not None:
            await self.restart()
        if self._proc and self._proc.stdin:
            data = text
            if not data.endswith("\n"):
                data += "\r\n"
            self._proc.stdin.write(data.encode("utf-8"))
            await self._proc.stdin.drain()

    async def restart(self, shell: Optional[str] = None) -> None:
        await self.close()
        self._closed = False
        if shell:
            self._shell = shell.lower()
        await self.start()

    async def close(self) -> None:
        self._closed = True
        for t in self._tasks:
            t.cancel()
        self._tasks.clear()
        if self._proc and self._proc.returncode is None:
            try:
                self._proc.terminate()
                await asyncio.wait_for(self._proc.wait(), timeout=2.0)
            except Exception:
                try:
                    self._proc.kill()
                except Exception:
                    pass
        self._proc = None
