@echo off
cd /d "%~dp0"
echo Requesting Administrator privileges for WinRemote...
powershell -NoProfile -Command "Start-Process -FilePath 'python' -ArgumentList 'main.py' -WorkingDirectory (Get-Location).Path -Verb RunAs"
