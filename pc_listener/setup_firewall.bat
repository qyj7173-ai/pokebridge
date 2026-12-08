@echo off
chcp 65001 >nul
title PokeBridge Firewall Setup (TCP 9527)

net session >nul 2>&1
if errorlevel 1 (
    echo [WARN] Requesting Administrator privilege for Windows Firewall...
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)

echo [INFO] Adding inbound firewall rule: PokeBridge Gateway TCP 9527 ...
netsh advfirewall firewall delete rule name="PokeBridge Gateway TCP 9527" >nul 2>&1
netsh advfirewall firewall add rule name="PokeBridge Gateway TCP 9527" dir=in action=allow protocol=TCP localport=9527 profile=any
if errorlevel 1 (
    echo [ERROR] Failed to add firewall rule.
) else (
    echo [OK] Inbound TCP 9527 allowed.
)
pause
