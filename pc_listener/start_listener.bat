@echo off
chcp 65001 >nul
setlocal EnableDelayedExpansion
title PokeBridge Listener Gateway (9527)
cd /d "%~dp0"

echo ==================================================
echo   POKEBRIDGE WINDOWS LISTENER GATEWAY (:9527)
echo ==================================================

set "TS_IP="
for /f "delims=" %%i in ('tailscale ip -4 2^>nul') do (
    set "TS_IP=%%i"
    goto :ts_done
)
:ts_done
if defined TS_IP (
    echo [NET] Tailscale IPv4 : !TS_IP!:9527
) else (
    echo [NET] Tailscale IPv4 : Not detected (check Tailscale)
)

where python >nul 2>&1
if errorlevel 1 (
    echo [ERROR] python not found in PATH. Please install Python 3.9+.
    pause
    exit /b 1
)

echo ==================================================
echo.
python -u "%~dp0poke_listener.py"
echo.
echo [INFO] Listener exited. Press any key to close...
pause >nul
