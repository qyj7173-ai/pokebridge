@echo off
chcp 65001 >nul
title PokeBridge Autostart Installer
setlocal

set "TARGET_BAT=%~dp0start_listener.bat"
set "STARTUP_DIR=%APPDATA%\Microsoft\Windows\Start Menu\Programs\Startup"
set "LINK_PATH=%STARTUP_DIR%\PokeBridgeListener.lnk"

echo [INFO] Creating minimized startup shortcut...
powershell -NoProfile -Command "$ws = New-Object -ComObject WScript.Shell; $sc = $ws.CreateShortcut('%LINK_PATH%'); $sc.TargetPath = '%TARGET_BAT%'; $sc.WorkingDirectory = '%~dp0'; $sc.WindowStyle = 7; $sc.Description = 'PokeBridge Windows Listener Gateway (9527)'; $sc.Save()"

if exist "%LINK_PATH%" (
    echo [OK] Autostart installed: %LINK_PATH%
) else (
    echo [ERROR] Failed to create startup shortcut.
)
pause
