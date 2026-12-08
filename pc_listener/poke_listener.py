#!/usr/bin/env python3
"""PokeBridge PC Listener Gateway (Windows, Python 3.9+ stdlib + Win32 ctypes)."""

from __future__ import annotations

import argparse
import ctypes
import ctypes.wintypes as wt
import hashlib
import hmac
import json
import mimetypes
import os
import re
import smtplib
import socket
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime
from email import encoders
from email.header import Header
from email.mime.base import MIMEBase
from email.mime.multipart import MIMEMultipart
from email.mime.text import MIMEText
from email.utils import formataddr
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, urlparse

SCRIPT_DIR = Path(__file__).resolve().parent
MAILER_CONFIG_PATH = SCRIPT_DIR / "mailer_config.json"
DEFAULT_BRIDGE_CANDIDATES = [
    r"G:\我的云端硬盘\Agent_Bridge",
    r"G:\My Drive\Agent_Bridge",
    r"D:\GoogleDrive\Agent_Bridge",
    os.path.expandvars(r"%USERPROFILE%\Google Drive\Agent_Bridge"),
]
PLACEHOLDER_PASS_MARKERS = ("在此填入", "YOUR_", "REPLACE_", "CHANGE_ME")


def _load_json_config() -> dict[str, Any]:
    if not MAILER_CONFIG_PATH.is_file():
        return {}
    try:
        return json.loads(MAILER_CONFIG_PATH.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        print(f"[WARN] 读取 {MAILER_CONFIG_PATH.name} 失败: {exc}", flush=True)
        return {}


def _detect_bridge_root(env_val: str) -> Path:
    if env_val.strip():
        return Path(env_val.strip())
    for cand in DEFAULT_BRIDGE_CANDIDATES:
        p = Path(cand)
        if p.exists():
            return p
    return Path(DEFAULT_BRIDGE_CANDIDATES[0])


def _is_valid_smtp_pass(raw: str) -> bool:
    val = raw.strip()
    if not val:
        return False
    return not any(marker in val for marker in PLACEHOLDER_PASS_MARKERS)


class GatewayConfig:
    def __init__(self) -> None:
        jcfg = _load_json_config()
        self.host: str = os.environ.get("POKE_HOST", str(jcfg.get("host", "0.0.0.0"))).strip() or "0.0.0.0"
        self.port: int = int(os.environ.get("POKE_PORT", str(jcfg.get("port", 9527))))
        self.token: str = os.environ.get("POKE_TOKEN", str(jcfg.get("token", "pokebridge-secret")))
        self.bridge_root: Path = _detect_bridge_root(
            os.environ.get("AGENT_BRIDGE_DIR", str(jcfg.get("bridge_root", "")))
        )
        self.dispatch_mode: str = (
            os.environ.get("POKE_DISPATCH_MODE", str(jcfg.get("dispatch_mode", "gui_hotkey"))).strip().lower()
            or "gui_hotkey"
        )
        kw_raw = os.environ.get("AGY_WINDOW_KEYWORDS", str(jcfg.get("window_keywords", "Antigravity,antigravity")))
        self.window_keywords: list[str] = [k.strip() for k in kw_raw.split(",") if k.strip()]
        self.chat_shortcut: str = os.environ.get("AGY_CHAT_SHORTCUT", str(jcfg.get("chat_shortcut", ""))).strip()
        self.new_chat_shortcut: str = os.environ.get("AGY_NEW_CHAT_SHORTCUT", str(jcfg.get("new_chat_shortcut", "ctrl+n"))).strip()
        self.cli_command: str = os.environ.get("POKE_CLI_CMD", str(jcfg.get("cli_command", ""))).strip()

        self.smtp_host: str = os.environ.get("POKE_SMTP_HOST", str(jcfg.get("smtp_host", "smtp.qq.com"))).strip()
        self.smtp_port: int = int(os.environ.get("POKE_SMTP_PORT", str(jcfg.get("smtp_port", 465))))
        self.smtp_user: str = os.environ.get("POKE_SMTP_USER", str(jcfg.get("smtp_user", ""))).strip()
        self.mail_to: str = os.environ.get("POKE_MAIL_TO", str(jcfg.get("mail_to", self.smtp_user))).strip()
        self.smtp_pass: str = os.environ.get("POKE_SMTP_PASS", str(jcfg.get("smtp_pass", ""))).strip()

        env_mail_en = os.environ.get("POKE_MAIL_ENABLED")
        if env_mail_en is not None:
            self.mail_enabled: bool = env_mail_en.strip().lower() in ("1", "true", "yes", "on")
        else:
            self.mail_enabled = bool(jcfg.get("mail_enabled", True))

        self.max_attach_mb: int = max(1, int(os.environ.get("POKE_MAX_ATTACH_MB", str(jcfg.get("max_attach_mb", 20)))))
        self.max_attach_count: int = max(1, int(os.environ.get("POKE_MAX_ATTACH_COUNT", str(jcfg.get("max_attach_count", 5)))))
        self.attach_allowed_roots: list[Path] = self._build_allowed_roots(jcfg)

    def _build_allowed_roots(self, jcfg: dict[str, Any]) -> list[Path]:
        candidates: list[str] = [str(self.bridge_root)]
        user_desktop = os.path.expandvars(r"%USERPROFILE%\Desktop")
        for default_dir in (user_desktop,):
            if default_dir and os.path.isdir(default_dir):
                candidates.append(default_dir)

        j_roots = jcfg.get("attach_allowed_roots")
        if isinstance(j_roots, list):
            candidates.extend(str(item).strip() for item in j_roots if str(item).strip())
        elif isinstance(j_roots, str) and j_roots.strip():
            candidates.extend(part.strip() for part in j_roots.split(",") if part.strip())

        env_roots = os.environ.get("POKE_ATTACH_ALLOWED_ROOTS", "").strip()
        if env_roots:
            candidates.extend(part.strip() for part in env_roots.split(",") if part.strip())

        roots: list[Path] = []
        seen: set[str] = set()
        for raw in candidates:
            norm = os.path.abspath(os.path.normpath(os.path.expandvars(raw)))
            key = os.path.normcase(norm)
            if key not in seen:
                seen.add(key)
                roots.append(Path(norm))
        return roots

    @property
    def mailer_ready(self) -> bool:
        return self.mail_enabled and bool(self.smtp_user) and bool(self.mail_to) and _is_valid_smtp_pass(self.smtp_pass)


def natural_sort_key(name: str) -> list[Any]:
    return [int(tok) if tok.isdigit() else tok.lower() for tok in re.split(r"(\d+)", name)]


def read_text_tolerant(path: Path, max_bytes: Optional[int] = None) -> str:
    raw = path.read_bytes() if max_bytes is None else path.open("rb").read(max_bytes)
    for enc in ("utf-8-sig", "utf-8", "gb18030", "gbk"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", errors="replace")


def is_gdoc_stub(path: Path) -> bool:
    if path.suffix.lower() == ".gdoc":
        return True
    try:
        head = read_text_tolerant(path, max_bytes=512).lstrip()
    except OSError:
        return False
    return head.startswith("{") and ('"doc_id"' in head or '"url"' in head)


def extract_markdown_title(path: Path) -> str:
    try:
        text = read_text_tolerant(path, max_bytes=4096)
    except OSError:
        return path.name
    for line in text.splitlines():
        stripped = line.strip()
        if stripped.startswith("#"):
            return stripped.lstrip("#").strip() or path.name
    for line in text.splitlines():
        stripped = line.strip()
        if stripped:
            return stripped[:80]
    return path.name


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def is_valid_task_candidate(path: Path) -> bool:
    if not path.is_file():
        return False
    name = path.name
    lower = name.lower()
    if lower.startswith((".", "_archived", "_old")):
        return False
    if lower.endswith((".gdoc", ".bak", ".tmp")):
        return False
    if not lower.endswith(".md"):
        return False
    if is_gdoc_stub(path):
        return False
    return True


def resolve_latest_task_in_dir(to_dir: Path) -> Optional[Path]:
    if not to_dir.is_dir():
        return None
    candidates: list[tuple[float, list[Any], Path]] = []
    try:
        entries = list(to_dir.iterdir())
    except OSError:
        return None
    for entry in entries:
        if not is_valid_task_candidate(entry):
            continue
        try:
            st = entry.stat()
        except OSError:
            continue
        candidates.append((st.st_mtime, natural_sort_key(entry.name), entry))
    if not candidates:
        return None
    candidates.sort(key=lambda item: (item[0], item[1]), reverse=True)
    return candidates[0][2]


def resolve_latest_task(project_dir: Path) -> Optional[Path]:
    return resolve_latest_task_in_dir(project_dir / "to_antigravity")


def is_task_already_completed(project_dir: Path, task_path: Path) -> bool:
    snap = project_dir / "from_antigravity" / "code_snapshot.txt"
    if not snap.is_file() or is_gdoc_stub(snap):
        return False
    try:
        snap_st = snap.stat()
        task_st = task_path.stat()
        if snap_st.st_size <= 0 or snap_st.st_mtime < task_st.st_mtime:
            return False
        head = read_text_tolerant(snap, max_bytes=1024)
        if re.search(r"(?im)^\s*Status:\s*\[ERROR\]", head):
            return False
        return True
    except OSError:
        return False


def wait_for_stable_file(path: Path, max_wait: float = 3.5, step: float = 0.3, confirm_gap: float = 0.15) -> bool:
    deadline = time.monotonic() + max_wait
    while time.monotonic() <= deadline:
        try:
            if path.is_file():
                s1 = path.stat()
                if s1.st_size > 0:
                    time.sleep(confirm_gap)
                    s2 = path.stat()
                    if s2.st_size == s1.st_size and s2.st_mtime_ns == s1.st_mtime_ns:
                        return True
        except OSError:
            pass
        time.sleep(step)
    return False


def scan_projects(bridge_root: Path) -> list[dict[str, Any]]:
    if not bridge_root.is_dir():
        return []
    now = time.time()
    items: list[dict[str, Any]] = []
    try:
        dirs = sorted([d for d in bridge_root.iterdir() if d.is_dir() and not d.name.startswith(".")], key=lambda p: p.name.lower())
    except OSError:
        return []
    for proj_dir in dirs:
        latest = resolve_latest_task(proj_dir)
        if latest is not None:
            try:
                st = latest.stat()
                items.append({
                    "name": proj_dir.name,
                    "has_task": True,
                    "latest_task_file": latest.name,
                    "file_age_sec": max(0, int(now - st.st_mtime)),
                    "size_bytes": st.st_size,
                })
                continue
            except OSError:
                pass
        items.append({
            "name": proj_dir.name,
            "has_task": False,
            "latest_task_file": "",
            "file_age_sec": -1,
            "size_bytes": 0,
        })
    return items


# =========================
# Win32 原生剪贴板、聚焦与 SendInput
# =========================

IS_WINDOWS = sys.platform == "win32"

CF_UNICODETEXT = 13
GMEM_MOVEABLE = 0x0002
SW_RESTORE = 9
INPUT_KEYBOARD = 1
KEYEVENTF_KEYUP = 0x0002
VK_CONTROL = 0x11
VK_MENU = 0x12
VK_SHIFT = 0x10
VK_RETURN = 0x0D
VK_V = 0x56

if IS_WINDOWS:
    user32 = ctypes.WinDLL("user32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

    ULONG_PTR = ctypes.c_uint64 if ctypes.sizeof(ctypes.c_void_p) == 8 else ctypes.c_uint32

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [
            ("wVk", wt.WORD),
            ("wScan", wt.WORD),
            ("dwFlags", wt.DWORD),
            ("time", wt.DWORD),
            ("dwExtraInfo", ULONG_PTR),
        ]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [("ki", KEYBDINPUT), ("_pad", ctypes.c_byte * 32)]

    class INPUT(ctypes.Structure):
        _fields_ = [("type", wt.DWORD), ("u", _INPUT_UNION)]

    kernel32.GlobalAlloc.argtypes = [wt.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = wt.HGLOBAL
    kernel32.GlobalLock.argtypes = [wt.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wt.HGLOBAL]
    kernel32.GlobalUnlock.restype = wt.BOOL
    kernel32.GlobalFree.argtypes = [wt.HGLOBAL]
    kernel32.GlobalFree.restype = wt.HGLOBAL

    user32.OpenClipboard.argtypes = [wt.HWND]
    user32.OpenClipboard.restype = wt.BOOL
    user32.EmptyClipboard.argtypes = []
    user32.EmptyClipboard.restype = wt.BOOL
    user32.SetClipboardData.argtypes = [wt.UINT, wt.HANDLE]
    user32.SetClipboardData.restype = wt.HANDLE
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wt.BOOL

    user32.SendInput.argtypes = [wt.UINT, ctypes.POINTER(INPUT), ctypes.c_int]
    user32.SendInput.restype = wt.UINT


def set_clipboard_unicode(text: str) -> bool:
    if not IS_WINDOWS:
        return False
    encoded = (text + "\0").encode("utf-16-le")
    for _ in range(5):
        if user32.OpenClipboard(None):
            hmem = None
            try:
                user32.EmptyClipboard()
                hmem = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(encoded))
                if not hmem:
                    raise OSError("GlobalAlloc failed")
                ptr = kernel32.GlobalLock(hmem)
                if not ptr:
                    raise OSError("GlobalLock failed")
                try:
                    ctypes.memmove(ptr, encoded, len(encoded))
                finally:
                    kernel32.GlobalUnlock(hmem)
                if not user32.SetClipboardData(CF_UNICODETEXT, hmem):
                    raise OSError("SetClipboardData failed")
                hmem = None  # ownership transferred to OS
                return True
            except Exception:
                if hmem:
                    kernel32.GlobalFree(hmem)
            finally:
                user32.CloseClipboard()
        time.sleep(0.06)

    # 回退 clip.exe UTF-16LE
    try:
        proc = subprocess.run(
            ["clip.exe"],
            input=text.encode("utf-16-le"),
            check=True,
            timeout=3,
        )
        return proc.returncode == 0
    except Exception:
        return False


PROCESS_QUERY_LIMITED_INFORMATION = 0x1000


def _get_process_exe_name(pid: int) -> str:
    if not IS_WINDOWS or pid <= 0:
        return ""
    hproc = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not hproc:
        return ""
    try:
        buf = ctypes.create_unicode_buffer(512)
        size = wt.DWORD(512)
        if kernel32.QueryFullProcessImageNameW(hproc, 0, buf, ctypes.byref(size)):
            return os.path.basename(buf.value).lower()
    finally:
        kernel32.CloseHandle(hproc)
    return ""


def find_target_window(keywords: list[str]) -> tuple[Optional[int], str]:
    if not IS_WINDOWS or not keywords:
        return None, ""
    own_console = kernel32.GetConsoleWindow()
    own_pid = os.getpid()
    kw_lower = [kw.lower() for kw in keywords]
    title_matches: list[tuple[int, str]] = []
    exe_matches: list[tuple[int, str]] = []
    enum_proc_t = ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)

    def _callback(hwnd: int, _lparam: int) -> bool:
        if hwnd == own_console or not user32.IsWindowVisible(hwnd):
            return True
        length = user32.GetWindowTextLengthW(hwnd)
        if length <= 0:
            return True
        buf = ctypes.create_unicode_buffer(length + 1)
        user32.GetWindowTextW(hwnd, buf, length + 1)
        title = buf.value.strip()
        if not title:
            return True
        pid = wt.DWORD(0)
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if pid.value == own_pid:
            return True
        lower_title = title.lower()
        if any(kw in lower_title for kw in kw_lower):
            title_matches.append((hwnd, title))
            return True
        exe_name = _get_process_exe_name(pid.value)
        if exe_name and any(kw in exe_name for kw in kw_lower):
            exe_matches.append((hwnd, title))
        return True

    user32.EnumWindows(enum_proc_t(_callback), 0)
    if title_matches:
        return title_matches[0]
    if exe_matches:
        return exe_matches[0]
    return None, ""


def _send_vk(vk: int, key_up: bool = False) -> None:
    flags = KEYEVENTF_KEYUP if key_up else 0
    inp = INPUT(type=INPUT_KEYBOARD)
    inp.u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=flags, time=0, dwExtraInfo=0)
    user32.SendInput(1, ctypes.byref(inp), ctypes.sizeof(INPUT))


def send_chord(vks: list[int]) -> None:
    if not IS_WINDOWS or not vks:
        return
    for vk in vks:
        _send_vk(vk, key_up=False)
    time.sleep(0.03)
    for vk in reversed(vks):
        _send_vk(vk, key_up=True)


def parse_shortcut(spec: str) -> list[int]:
    if not spec.strip():
        return []
    mod_map = {"ctrl": VK_CONTROL, "control": VK_CONTROL, "alt": VK_MENU, "shift": VK_SHIFT}
    vks: list[int] = []
    for part in spec.lower().split("+"):
        tok = part.strip()
        if not tok:
            continue
        if tok in mod_map:
            vks.append(mod_map[tok])
        elif tok in ("enter", "return"):
            vks.append(VK_RETURN)
        elif len(tok) == 1 and tok.isalnum():
            vks.append(ord(tok.upper()))
    return vks


def focus_window_force(hwnd: int) -> bool:
    if not IS_WINDOWS or not hwnd:
        return False
    try:
        if user32.IsIconic(hwnd):
            user32.ShowWindow(hwnd, SW_RESTORE)
        fg_hwnd = user32.GetForegroundWindow()
        cur_tid = kernel32.GetCurrentThreadId()
        fg_tid = user32.GetWindowThreadProcessId(fg_hwnd, None) if fg_hwnd else 0
        tgt_tid = user32.GetWindowThreadProcessId(hwnd, None)

        attached_fg = False
        attached_tgt = False
        try:
            if fg_tid and fg_tid != cur_tid:
                attached_fg = bool(user32.AttachThreadInput(cur_tid, fg_tid, True))
            if tgt_tid and tgt_tid != cur_tid:
                attached_tgt = bool(user32.AttachThreadInput(cur_tid, tgt_tid, True))
            # 释放虚拟 Alt 破除 Windows 前台锁
            _send_vk(VK_MENU, key_up=False)
            _send_vk(VK_MENU, key_up=True)
            user32.BringWindowToTop(hwnd)
            user32.SetForegroundWindow(hwnd)
        finally:
            if attached_tgt:
                user32.AttachThreadInput(cur_tid, tgt_tid, False)
            if attached_fg:
                user32.AttachThreadInput(cur_tid, fg_tid, False)

        time.sleep(0.08)
        return user32.GetForegroundWindow() == hwnd
    except Exception:
        return False


def invoke_standalone_new_chat_uia(hwnd: int, timeout_sec: float = 4.0) -> tuple[bool, str]:
    """通过 Windows UI Automation 点击 Antigravity 侧栏「会话列表」旁的「新建会话」按钮，创建不绑定工作区的独立会话。"""
    if not IS_WINDOWS or not hwnd:
        return False, "非 Windows 或无效窗口句柄"
    ps_script = f"""
$ErrorActionPreference = 'Stop'
$HwndVal = [long]{int(hwnd)}
Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
$win = [System.Windows.Automation.AutomationElement]::FromHandle([IntPtr]$HwndVal)
if (-not $win) {{ Write-Output 'ERR:NO_WINDOW'; exit 1 }}

$btnCond = New-Object System.Windows.Automation.PropertyCondition(
    [System.Windows.Automation.AutomationElement]::ControlTypeProperty,
    [System.Windows.Automation.ControlType]::Button
)

function Find-StandaloneNewChatBtn($root) {{
    $btns = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $btnCond)
    $hdr = $null
    foreach ($b in $btns) {{
        try {{
            $n = $b.Current.Name
            if ($n -in @('会话列表', 'Conversations')) {{
                $hdr = $b
                break
            }}
        }} catch {{}}
    }}
    if (-not $hdr) {{ return $null }}
    $hr = $hdr.Current.BoundingRectangle
    foreach ($b in $btns) {{
        try {{
            $n = $b.Current.Name
            if ($n -in @('新建会话', 'New conversation', 'New Conversation')) {{
                $r = $b.Current.BoundingRectangle
                if ([Math]::Abs($r.Top - $hr.Top) -le 48 -and $r.Left -gt $hr.Left) {{
                    return $b
                }}
            }}
        }} catch {{}}
    }}
    return $null
}}

$target = Find-StandaloneNewChatBtn $win
if (-not $target) {{
    $btns = $win.FindAll([System.Windows.Automation.TreeScope]::Descendants, $btnCond)
    foreach ($b in $btns) {{
        try {{
            if ($b.Current.Name -in @('切换侧边栏', 'Toggle Sidebar', 'Toggle sidebar')) {{
                $inv = $b.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern)
                $inv.Invoke()
                Start-Sleep -Milliseconds 280
                break
            }}
        }} catch {{}}
    }}
    $target = Find-StandaloneNewChatBtn $win
}}

if (-not $target) {{ Write-Output 'ERR:BTN_NOT_FOUND'; exit 2 }}

try {{
    if ($target.Current.IsOffscreen) {{
        $scroll = $target.GetCurrentPattern([System.Windows.Automation.ScrollItemPattern]::Pattern)
        $scroll.ScrollIntoView()
        Start-Sleep -Milliseconds 120
    }}
}} catch {{}}

$invoke = $target.GetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern)
$invoke.Invoke()
Write-Output 'OK:INVOKED'
"""
    try:
        proc = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", ps_script],
            capture_output=True,
            text=True,
            timeout=timeout_sec,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        out = (proc.stdout or "").strip()
        if proc.returncode == 0 and "OK:INVOKED" in out:
            return True, "已通过 UIA 触发「会话列表 -> 新建会话」"
        err = (proc.stderr or "").strip()
        return False, f"UIA 未命中 ({out or err or proc.returncode})"
    except Exception as exc:
        return False, f"UIA 调用异常: {exc}"


def dispatch_to_antigravity(
    cfg: GatewayConfig,
    prompt_text: str,
    new_chat: bool = False,
    standalone_new_chat: bool = False,
) -> tuple[str, bool, str, str]:
    """返回 (status, focused, window_title, message)"""
    clip_ok = set_clipboard_unicode(prompt_text)
    if not clip_ok:
        return "error", False, "", "写入系统剪贴板失败"

    if cfg.dispatch_mode == "clipboard_only":
        return "clipboard_staged", False, "", "已写入剪贴板 (clipboard_only 模式)"

    if cfg.dispatch_mode == "cli" and cfg.cli_command:
        try:
            subprocess.Popen(cfg.cli_command, shell=True)
            return "dispatched", True, "CLI", "已写入剪贴板并触发 CLI 命令"
        except Exception as exc:
            return "clipboard_staged", False, "", f"CLI 触发失败({exc})，指令已暂存剪贴板"

    hwnd, win_title = find_target_window(cfg.window_keywords)
    if not hwnd:
        return "clipboard_staged", False, "", "未检测到 Antigravity 窗口，指令已写入剪贴板"

    focused = focus_window_force(hwnd)
    if not focused:
        return "clipboard_staged", False, win_title, "窗口无法抢占前台(可能锁屏)，指令已写入剪贴板"

    time.sleep(0.28)
    standalone_ok = False
    if standalone_new_chat:
        standalone_ok, uia_msg = invoke_standalone_new_chat_uia(hwnd)
        print(f"[DISPATCH] 独立野会话 UIA: {uia_msg}", flush=True)
        if standalone_ok:
            time.sleep(0.65)

    if not standalone_ok:
        new_chat_vks = parse_shortcut(cfg.new_chat_shortcut) if new_chat else []
        if new_chat_vks:
            send_chord(new_chat_vks)
            time.sleep(0.55)
        else:
            shortcut_vks = parse_shortcut(cfg.chat_shortcut)
            if shortcut_vks:
                send_chord(shortcut_vks)
                time.sleep(0.18)

    send_chord([VK_CONTROL, VK_V])
    time.sleep(0.18)
    send_chord([VK_RETURN])
    mode_tag = "独立新会话" if standalone_ok else win_title
    return "dispatched", True, win_title, f"已唤醒并派发至 {mode_tag}"


# =========================
# QQ 邮箱自动汇报与快照监听线程
# =========================

ERROR_MARKERS = ("[ERROR]", "BUILD FAILED", "编译失败", "报错")
MAIL_GATE_TTL_SEC = 7200.0
MAIL_GATE_LOCK = threading.Lock()
DUAL_POOL_MAIL_ARMED: dict[str, dict[str, Any]] = {}
DELIVERY_SUBDIRS = ("docs", "sheets", "bundles")
BLACKLIST_EXACT_NAMES = {
    "mailer_config.json",
    ".env",
    "id_rsa",
    "credentials.json",
    "token.json",
}
BLACKLIST_SUFFIXES = (".pem", ".key", ".p12")


def ensure_delivery_subdirs(bridge_root: Path, project: str) -> Path:
    from_dir = bridge_root / project / "from_antigravity"
    os.makedirs(from_dir, exist_ok=True)
    for sub in DELIVERY_SUBDIRS:
        os.makedirs(from_dir / sub, exist_ok=True)
    return from_dir


def is_blacklisted_attachment(path: Path) -> bool:
    name_lower = path.name.lower()
    if name_lower in BLACKLIST_EXACT_NAMES:
        return True
    if name_lower.startswith(".env."):
        return True
    if name_lower.endswith(BLACKLIST_SUFFIXES):
        return True
    return False


def is_path_in_allowed_roots(path: Path, allowed_roots: list[Path]) -> bool:
    try:
        target_norm = os.path.normcase(os.path.abspath(os.path.normpath(str(path))))
    except Exception:
        return False
    for root in allowed_roots:
        try:
            root_norm = os.path.normcase(os.path.abspath(os.path.normpath(str(root))))
            if os.path.commonpath([root_norm, target_norm]) == root_norm:
                return True
        except ValueError:
            continue
    return False


def _clean_attachment_candidate(raw: str) -> Optional[str]:
    cand = raw.strip()
    if not cand:
        return None
    cand = re.sub(r"^(?:[-*•]+|\d+[.)、])\s*", "", cand).strip()
    cand = cand.strip("`").strip().strip("\"'").strip()
    if not cand or cand.lower() in ("无", "none", "n/a", "null", "-", "—"):
        return None
    if not os.path.exists(cand):
        trimmed = re.sub(r"\s*[（(][^）)]*[）)]\s*$", "", cand).strip().strip("`").strip("\"'").strip()
        if trimmed:
            cand = trimmed
    if not cand or cand.lower() in ("无", "none", "n/a", "null", "-", "—"):
        return None
    # 过滤掉纯说明性文字（无路径分隔符且无盘符）
    if "\\" not in cand and "/" not in cand and not re.match(r"^[A-Za-z]:", cand):
        return None
    return os.path.abspath(os.path.normpath(cand))


def parse_snapshot_attachments(snapshot_text: str) -> list[str]:
    raw_candidates: list[str] = []
    lines = snapshot_text.splitlines()
    in_section = False
    section_re = re.compile(r"^\s*\[(交付附件|邮件附件|attachments)\]\s*$", re.IGNORECASE)
    other_section_re = re.compile(r"^\s*\[[^\]]+\]\s*$")
    inline_re = re.compile(r"^\s*(?:[-*•]\s*)?attachments?\s*[:：]\s*(.+)$", re.IGNORECASE)

    for line in lines:
        if section_re.match(line):
            in_section = True
            continue
        if in_section:
            if other_section_re.match(line):
                in_section = False
            elif line.strip():
                raw_candidates.append(line)
                continue
        m_inline = inline_re.match(line)
        if m_inline:
            rhs = m_inline.group(1).strip()
            for piece in re.split(r"[;；]", rhs):
                if piece.strip():
                    raw_candidates.append(piece.strip())

    results: list[str] = []
    seen: set[str] = set()
    for raw in raw_candidates:
        cleaned = _clean_attachment_candidate(raw)
        if not cleaned:
            continue
        key = os.path.normcase(cleaned)
        if key not in seen:
            seen.add(key)
            results.append(cleaned)
    return results


def read_file_with_retry(path: Path, retries: int = 3, delay_sec: float = 0.4) -> tuple[Optional[bytes], Optional[str]]:
    last_err = ""
    for attempt in range(retries):
        try:
            with path.open("rb") as f:
                return f.read(), None
        except (PermissionError, OSError) as exc:
            last_err = str(exc)
            if attempt < retries - 1:
                time.sleep(delay_sec)
    return None, last_err


def prepare_email_attachments(
    cfg: GatewayConfig,
    candidate_paths: list[str],
) -> tuple[list[tuple[str, bytes, str, str]], list[str]]:
    """返回 (attached_items, status_lines)，attached_items 每项为 (basename, data, maintype, subtype)。"""
    max_bytes = cfg.max_attach_mb * 1024 * 1024
    attached_items: list[tuple[str, bytes, str, str]] = []
    status_lines: list[str] = []
    total_attached_bytes = 0

    for raw_path in candidate_paths:
        p = Path(raw_path)
        basename = p.name or raw_path

        if is_blacklisted_attachment(p):
            status_lines.append(f"- [安全拦截 · 敏感凭证禁止发送] {basename}")
            continue

        if not is_path_in_allowed_roots(p, cfg.attach_allowed_roots):
            status_lines.append(f"- [安全拦截 · 超出允许目录] {raw_path}")
            continue

        if not p.exists() or not p.is_file():
            status_lines.append(f"- [未找到文件] {raw_path}")
            continue

        try:
            file_size = p.stat().st_size
        except OSError:
            status_lines.append(f"- [被占用未附带 · 请前往 Google Drive 取件] {basename}")
            continue

        size_mb = file_size / (1024.0 * 1024.0)
        if (
            file_size > max_bytes
            or (total_attached_bytes + file_size) > max_bytes
            or len(attached_items) >= cfg.max_attach_count
        ):
            status_lines.append(
                f"- [超限走云盘] {basename} ({size_mb:.2f} MB > {cfg.max_attach_mb} MB 限制) — 已归档至 Google Drive，请在云盘取件"
            )
            continue

        data, err = read_file_with_retry(p, retries=3, delay_sec=0.4)
        if data is None:
            status_lines.append(f"- [被占用未附带 · 请前往 Google Drive 取件] {basename} ({err})")
            continue

        mime_type, _ = mimetypes.guess_type(str(p))
        if mime_type and "/" in mime_type:
            maintype, subtype = mime_type.split("/", 1)
        else:
            maintype, subtype = "application", "octet-stream"

        attached_items.append((basename, data, maintype, subtype))
        total_attached_bytes += len(data)
        status_lines.append(f"- [已随邮件附带] {basename} ({len(data) / (1024.0 * 1024.0):.2f} MB)（云盘同步备份）")

    return attached_items, status_lines


def get_snapshot_hash(bridge_root: Path, project: str) -> str:
    snap = bridge_root / project / "from_antigravity" / "code_snapshot.txt"
    if not snap.is_file() or is_gdoc_stub(snap):
        return ""
    try:
        return sha256_file(snap) if snap.stat().st_size > 0 else ""
    except OSError:
        return ""


def arm_dual_pool_mail(
    bridge_root: Path,
    project: str,
    task_file: str,
    mail_enabled: bool,
    dual_pool: bool,
    send_file: bool = False,
) -> None:
    effective_mail = bool(mail_enabled or send_file)
    effective_file = bool(send_file and effective_mail and dual_pool)
    baseline_hash = get_snapshot_hash(bridge_root, project)
    now = time.time()
    with MAIL_GATE_LOCK:
        prev = DUAL_POOL_MAIL_ARMED.get(project, {})
        DUAL_POOL_MAIL_ARMED[project] = {
            "armed": bool(effective_mail and dual_pool),
            "dual_pool": bool(dual_pool),
            "send_file": effective_file,
            "armed_at": now,
            "task_file": task_file,
            "baseline_hash": baseline_hash,
            "last_sent_hash": prev.get("last_sent_hash", ""),
        }
    state_str = "ARMED" if (effective_mail and dual_pool) else "DISARMED"
    print(
        f"[MAIL GATE] {project} -> {state_str} (task={task_file}, dual_pool={dual_pool}, send_file={effective_file})",
        flush=True,
    )


def update_mail_state(
    project: str,
    mail_enabled: bool,
    send_file: Optional[bool] = None,
) -> tuple[str, str]:
    now = time.time()
    with MAIL_GATE_LOCK:
        entry = DUAL_POOL_MAIL_ARMED.get(project)
        if not mail_enabled:
            if entry is not None:
                entry["armed"] = False
                entry["send_file"] = False
            print(f"[MAIL GATE] {project} -> DISARMED (手机端主动关闭，send_file=False)", flush=True)
            return "disarmed", f"{project} 已即时撤防，不再发信/附带文件"

        if entry is not None and entry.get("dual_pool") and (now - float(entry.get("armed_at", 0.0))) <= MAIL_GATE_TTL_SEC:
            entry["armed"] = True
            if send_file is not None:
                entry["send_file"] = bool(send_file)
            sf = bool(entry.get("send_file", False))
            print(f"[MAIL GATE] {project} -> RE-ARMED (有效双池窗口内恢复, send_file={sf})", flush=True)
            return "armed", f"{project} 邮件汇报已恢复布防 (FILE={'ON' if sf else 'OFF'})"

        return "standby", "开关已记为开启，待下次双池派单时生效"


def get_armed_mail_projects() -> list[str]:
    now = time.time()
    with MAIL_GATE_LOCK:
        return [
            proj
            for proj, entry in DUAL_POOL_MAIL_ARMED.items()
            if entry.get("armed")
            and entry.get("dual_pool")
            and (now - float(entry.get("armed_at", 0.0))) <= MAIL_GATE_TTL_SEC
        ]


def send_qq_mail(
    cfg: GatewayConfig,
    subject: str,
    body: str,
    attachments: Optional[list[tuple[str, bytes, str, str]]] = None,
) -> tuple[bool, str]:
    if not cfg.mailer_ready:
        return False, "QQ 邮箱未就绪（请先在 mailer_config.json 或 POKE_SMTP_PASS 填入 16 位授权码）"
    if attachments:
        msg: Any = MIMEMultipart("mixed")
        msg.attach(MIMEText(body, "plain", "utf-8"))
        for basename, data, maintype, subtype in attachments:
            part = MIMEBase(maintype, subtype)
            part.set_payload(data)
            encoders.encode_base64(part)
            part.add_header("Content-Disposition", "attachment", filename=("utf-8", "", basename))
            msg.attach(part)
    else:
        msg = MIMEText(body, "plain", "utf-8")

    msg["Subject"] = Header(subject, "utf-8")
    msg["From"] = formataddr((str(Header("PokeBridge Gateway", "utf-8")), cfg.smtp_user))
    msg["To"] = cfg.mail_to
    try:
        with smtplib.SMTP_SSL(cfg.smtp_host, cfg.smtp_port, timeout=30) as server:
            server.login(cfg.smtp_user, cfg.smtp_pass)
            server.sendmail(cfg.smtp_user, [cfg.mail_to], msg.as_string())
        att_info = f" (含 {len(attachments)} 个附件)" if attachments else ""
        return True, f"邮件已发送至 {cfg.mail_to}{att_info}"
    except Exception as exc:
        return False, f"发信失败: {exc}"


def send_test_mail(cfg: GatewayConfig) -> tuple[bool, str]:
    now_str = datetime.now().strftime("%Y-%m-%d %H:%M:%S")
    subject = f"[PokeBridge · 测试] 网关邮箱连通验证 ({datetime.now().strftime('%H:%M')})"
    body = (
        f"PokeBridge QQ 邮箱自动汇报测试成功。\n"
        f"主机名: {socket.gethostname()}\n"
        f"时间: {now_str}\n"
        f"桥接目录: {cfg.bridge_root}\n"
    )
    return send_qq_mail(cfg, subject, body)


class SnapshotMailerThread(threading.Thread):
    def __init__(self, cfg: GatewayConfig, interval_sec: float = 2.0) -> None:
        super().__init__(name="SnapshotMailerThread", daemon=True)
        self.cfg = cfg
        self.interval_sec = interval_sec
        self._stop_event = threading.Event()
        self._baseline: dict[str, tuple[int, str]] = {}

    def stop(self) -> None:
        self._stop_event.set()

    def _iter_snapshots(self) -> list[tuple[str, Path]]:
        root = self.cfg.bridge_root
        if not root.is_dir():
            return []
        found: list[tuple[str, Path]] = []
        try:
            for proj_dir in root.iterdir():
                if not proj_dir.is_dir() or proj_dir.name.startswith("."):
                    continue
                snap = proj_dir / "from_antigravity" / "code_snapshot.txt"
                if snap.is_file() and not is_gdoc_stub(snap):
                    found.append((proj_dir.name, snap))
        except OSError:
            pass
        return found

    def _init_baseline(self) -> None:
        for proj, snap in self._iter_snapshots():
            try:
                st = snap.stat()
                if st.st_size > 0:
                    self._baseline[proj] = (st.st_mtime_ns, sha256_file(snap))
            except OSError:
                continue

    def run(self) -> None:
        self._init_baseline()
        print(
            f"[MAILER] 快照监听已启动（双前提门控模式），基线项目数: {len(self._baseline)} | 邮件就绪: {self.cfg.mailer_ready}",
            flush=True,
        )
        while not self._stop_event.wait(self.interval_sec):
            now = time.time()
            with MAIL_GATE_LOCK:
                armed_snapshot = [
                    (proj, dict(entry))
                    for proj, entry in DUAL_POOL_MAIL_ARMED.items()
                    if entry.get("armed")
                ]

            for proj, entry in armed_snapshot:
                # 前提 B：必须处于双池派单有效窗口且存在有效施工单
                if not entry.get("dual_pool") or (now - float(entry.get("armed_at", 0.0))) > MAIL_GATE_TTL_SEC:
                    with MAIL_GATE_LOCK:
                        cur = DUAL_POOL_MAIL_ARMED.get(proj)
                        if cur is not None:
                            cur["armed"] = False
                    continue

                proj_dir = self.cfg.bridge_root / proj
                if entry.get("task_file") != "__quick__" and resolve_latest_task(proj_dir) is None:
                    continue

                snap = proj_dir / "from_antigravity" / "code_snapshot.txt"
                if not snap.is_file() or is_gdoc_stub(snap):
                    continue
                try:
                    st1 = snap.stat()
                    if st1.st_size <= 0:
                        continue
                    digest1 = sha256_file(snap)
                except OSError:
                    continue

                if digest1 == entry.get("baseline_hash") or digest1 == entry.get("last_sent_hash"):
                    continue

                # 等待 2.0s 再次采样确认写完
                if self._stop_event.wait(2.0):
                    return
                try:
                    if not snap.is_file() or is_gdoc_stub(snap):
                        continue
                    st2 = snap.stat()
                    digest2 = sha256_file(snap)
                except OSError:
                    continue
                if st2.st_size != st1.st_size or digest2 != digest1:
                    continue

                # 二次确认发信前未被手机端撤防，并读取 send_file 门控状态
                with MAIL_GATE_LOCK:
                    cur = DUAL_POOL_MAIL_ARMED.get(proj)
                    if not cur or not cur.get("armed") or not cur.get("dual_pool"):
                        continue
                    send_file_active = bool(cur.get("armed") and cur.get("send_file", False))

                self._baseline[proj] = (st2.st_mtime_ns, digest2)
                sent_ok = self._notify_snapshot(proj, snap, st2.st_size, send_file=send_file_active)
                if sent_ok:
                    with MAIL_GATE_LOCK:
                        cur = DUAL_POOL_MAIL_ARMED.get(proj)
                        if cur is not None:
                            cur["armed"] = False
                            cur["send_file"] = False
                            cur["last_sent_hash"] = digest2
                    print(f"[MAIL GATE] {proj} 本轮汇报已交付，自动撤防", flush=True)

    def _notify_snapshot(self, project: str, snap: Path, size_bytes: int, send_file: bool = False) -> bool:
        try:
            content = read_text_tolerant(snap)
        except OSError as exc:
            print(f"[MAILER] 读取快照失败 ({project}): {exc}", flush=True)
            return False

        status_match = re.search(r"(?im)^\s*Status:\s*\[(DONE|ERROR)\]", content)
        if status_match:
            has_err = status_match.group(1).upper() == "ERROR"
        else:
            has_err = (
                any(marker in content for marker in ("[ERROR]", "BUILD FAILED", "编译失败", "Traceback (most recent call last)"))
                or bool(re.search(r"(?<![零无未0\s])报错", content))
            )
        status_tag = "⚠️ 异常/需介入" if has_err else "✅ 完工汇报"
        now_dt = datetime.now()

        attached_items: list[tuple[str, bytes, str, str]] = []
        delivery_banner = ""
        if send_file:
            candidates = parse_snapshot_attachments(content)
            if candidates:
                attached_items, status_lines = prepare_email_attachments(self.cfg, candidates)
                delivery_banner = "[文件双保险交付状态]\n" + "\n".join(status_lines) + "\n\n"
            else:
                delivery_banner = "[文件双保险交付状态]\n- 本次快照未检测到 [交付附件] 路径，仅发送文字汇报。\n\n"

        att_tag = f"[含{len(attached_items)}个附件]" if attached_items else ""
        subject = f"[PokeBridge · {status_tag}]{att_tag} {project} 快照回传 ({now_dt.strftime('%H:%M')})"

        if len(content) > 15000:
            body_content = (
                content[:8000]
                + f"\n\n... [内容过长已截断，原始长度 {len(content)} 字符，保留头 8000 + 尾 6000] ...\n\n"
                + content[-6000:]
            )
        else:
            body_content = content

        meta = (
            f"项目: {project}\n"
            f"主机: {socket.gethostname()}\n"
            f"时间: {now_dt.strftime('%Y-%m-%d %H:%M:%S')}\n"
            f"路径: {snap}\n"
            f"大小: {size_bytes} bytes\n"
            f"{'=' * 48}\n\n"
        )
        ok, msg = send_qq_mail(
            self.cfg,
            subject,
            delivery_banner + meta + body_content,
            attachments=attached_items if attached_items else None,
        )
        level = "OK" if ok else "WARN"
        print(f"[MAILER {level}] {project}: {msg}", flush=True)
        return ok


# =========================
# HTTP 网关路由 (5 端点)
# =========================

POKE_LOCK = threading.Lock()
DEDUP_CACHE: dict[tuple[str, str], float] = {}
DEDUP_WINDOW_SEC = 10.0


def build_quick_prompt(
    cfg: GatewayConfig,
    quick_prompt: str,
    mail_enabled: bool,
    send_file: bool,
    requested_files: str = "",
) -> str:
    req_clean = requested_files.strip()
    if send_file:
        gen_from = ensure_delivery_subdirs(cfg.bridge_root, "General")
        snap_abs = gen_from / "code_snapshot.txt"
        if req_clean:
            return (
                f"{quick_prompt}\n\n"
                f"（完成后仅将用户明确指定的以下文件（{req_clean}）归档至 {gen_from} 下对应分类子目录 docs/sheets/bundles（保留原文件不丢失），"
                f"并将简要执行结果以 UTF-8 纯文本覆盖写入 {snap_abs}，首行标注 Status: [DONE] 或 [ERROR]，"
                "末尾新增 [交付附件] 区块逐行写出这些指定文件的本地绝对路径；严禁附带或打包其他未点名的源码、中间产物或报告。）"
            )
        return (
            f"{quick_prompt}\n\n"
            f"（完成后将简要执行结果以 UTF-8 纯文本覆盖写入 {snap_abs}，首行标注 Status: [DONE] 或 [ERROR]。"
            f"仅当任务指令中明确点名要求发送某个特定文件时，才将该指定文件归档至 {gen_from} 下 docs/sheets/bundles 并写入末尾 [交付附件] 区块；"
            "严禁把所有生成文件全量打包发送。若未明确指定任何文件，则不要输出 [交付附件]。）"
        )
    if mail_enabled:
        gen_from = cfg.bridge_root / "General" / "from_antigravity"
        os.makedirs(gen_from, exist_ok=True)
        snap_abs = gen_from / "code_snapshot.txt"
        return (
            f"{quick_prompt}\n\n"
            f"（完成后请将简要执行结果以 UTF-8 纯文本覆盖写入 {snap_abs}，"
            "首行标注 Status: [DONE] 或 [ERROR]，以便触发双池邮箱汇报；除非明确要求，否则不要将文件复制到 from_antigravity 子目录，也不要输出 [交付附件]。）"
        )
    return quick_prompt


def build_workspace_prompt(
    cfg: GatewayConfig,
    project: str,
    resolved: Path,
    mail_enabled: bool,
    send_file: bool,
    requested_files: str = "",
) -> str:
    req_clean = requested_files.strip()
    if send_file:
        deliver_root = ensure_delivery_subdirs(cfg.bridge_root, project)
        if req_clean:
            return (
                f"请调用 dual-pool-bridge Skill 执行项目 {project} 的施工单：{resolved}"
                f"（已开启双池邮箱汇报 + 按需文件交付：仅将用户明确指定的以下文件（{req_clean}）归档至 {deliver_root} "
                "对应分类子目录 docs/sheets/bundles 并写入 code_snapshot.txt 末尾的 [交付附件] 区块；"
                "严禁附带或打包其他未点名的源码、中间产物或报告）。"
            )
        return (
            f"请调用 dual-pool-bridge Skill 执行项目 {project} 的施工单：{resolved}"
            f"（已开启双池邮箱汇报 + 按需文件交付：仅当施工单或任务指令中明确点名要求发送某个特定文件时，"
            f"才将该指定文件归档至 {deliver_root} 并写入 code_snapshot.txt 末尾的 [交付附件] 区块；"
            "严禁把所有生成文件全量打包发送。若未明确指定任何文件，则不要输出 [交付附件]）。"
        )
    if mail_enabled:
        return (
            f"请调用 dual-pool-bridge Skill 执行项目 {project} 的施工单：{resolved}"
            "（已开启双池邮箱汇报；除非施工单明确要求，否则不要将生成文件/源码包/报告复制到 from_antigravity 子目录，也不要输出 [交付附件]）。"
        )
    return (
        f"请调用 dual-pool-bridge Skill 执行项目 {project} 的施工单：{resolved}"
        "（未开启邮箱汇报；除非施工单明确要求，否则不要将生成文件/源码包/报告复制到 from_antigravity 子目录，也不要输出 [交付附件]）。"
    )


def resolve_task_for_poke(cfg: GatewayConfig, project: str, task_rel_path: str) -> tuple[Optional[Path], Optional[str]]:
    bridge_root = cfg.bridge_root.resolve()
    proj_clean = re.sub(r"[^A-Za-z0-9._\-\u4e00-\u9fff]", "", project.strip()) or "NanoMaw"
    proj_dir = (bridge_root / proj_clean).resolve()
    try:
        if os.path.commonpath([str(bridge_root), str(proj_dir)]) != str(bridge_root):
            return None, "非法项目路径"
    except ValueError:
        return None, "非法项目路径"

    rel = task_rel_path.strip().replace("\\", "/").lstrip("/")
    explicit_path: Optional[Path] = None
    if rel:
        # 兼容 Agent_Bridge/<proj>/... 或 <proj>/...
        if rel.lower().startswith("agent_bridge/"):
            rel_sub = rel[len("agent_bridge/"):]
        else:
            rel_sub = rel
        cand = (bridge_root / rel_sub).resolve()
        try:
            if os.path.commonpath([str(bridge_root), str(cand)]) != str(bridge_root):
                return None, "检测到路径穿越，已拦截"
        except ValueError:
            return None, "检测到路径穿越，已拦截"
        explicit_path = cand

    latest = resolve_latest_task(proj_dir)
    if explicit_path is not None:
        if explicit_path.is_dir():
            # 支持只写到 to_antigravity 目录或项目目录，自动锁定其中最新 .md
            picked = resolve_latest_task_in_dir(explicit_path)
            if picked is None and (explicit_path / "to_antigravity").is_dir():
                picked = resolve_latest_task_in_dir(explicit_path / "to_antigravity")
            if picked is not None:
                return picked, None
        is_default_current = explicit_path.name.lower() == "current_task.md"
        if is_default_current and latest is not None:
            if not explicit_path.exists() or latest.resolve() != explicit_path.resolve():
                return latest, None
        if explicit_path.is_file():
            return explicit_path, None

    if latest is not None:
        return latest, None
    return explicit_path, None


class PokeHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address: tuple[str, int], cfg: GatewayConfig) -> None:
        super().__init__(server_address, PokeHandler)
        self.cfg = cfg


class PokeHandler(BaseHTTPRequestHandler):
    server: PokeHTTPServer

    def log_message(self, fmt: str, *args: Any) -> None:
        ts = datetime.now().strftime("%H:%M:%S")
        print(f"[{ts}] {self.address_string()} {fmt % args}", flush=True)

    def _send_json(self, code: int, payload: dict[str, Any]) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def _check_auth(self) -> bool:
        req_token = self.headers.get("X-Poke-Token", "")
        if not hmac.compare_digest(req_token, self.server.cfg.token):
            self._send_json(401, {"ok": False, "message": "鉴权口令无效 (X-Poke-Token)"})
            return False
        return True

    def do_GET(self) -> None:
        if not self._check_auth():
            return
        parsed = urlparse(self.path)
        if parsed.path == "/health":
            self._handle_health()
        elif parsed.path == "/preview":
            qs = parse_qs(parsed.query)
            self._handle_preview(qs.get("project", ["NanoMaw"])[0])
        elif parsed.path == "/snapshot":
            qs = parse_qs(parsed.query)
            self._handle_snapshot(qs.get("project", ["NanoMaw"])[0])
        else:
            self._send_json(404, {"ok": False, "message": f"未知接口: {parsed.path}"})

    def do_POST(self) -> None:
        if not self._check_auth():
            return
        parsed = urlparse(self.path)
        if parsed.path == "/poke":
            self._handle_poke()
        elif parsed.path == "/mail_state":
            self._handle_mail_state()
        elif parsed.path == "/test_mail":
            ok, msg = send_test_mail(self.server.cfg)
            self._send_json(200 if ok else 500, {"ok": ok, "message": msg})
        else:
            self._send_json(404, {"ok": False, "message": f"未知接口: {parsed.path}"})

    def _handle_mail_state(self) -> None:
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(min(length, 16384)) if length > 0 else b"{}"
        try:
            body = json.loads(raw.decode("utf-8"))
        except Exception:
            self._send_json(400, {"ok": False, "message": "JSON 请求体无效"})
            return
        project = str(body.get("project", "NanoMaw")).strip() or "NanoMaw"
        send_file_raw = body.get("send_file", None)
        send_file: Optional[bool] = None if send_file_raw is None else bool(send_file_raw)
        mail_enabled = bool(body.get("mail_enabled", False))
        if send_file is True:
            mail_enabled = True
        status, msg = update_mail_state(project, mail_enabled, send_file=send_file)
        self._send_json(200, {
            "ok": True,
            "project": project,
            "mail_enabled": mail_enabled,
            "send_file": bool(send_file) if (mail_enabled and send_file is not None) else False,
            "status": status,
            "message": msg,
            "armed_mail_projects": get_armed_mail_projects(),
        })

    def _handle_health(self) -> None:
        cfg = self.server.cfg
        hwnd, win_title = find_target_window(cfg.window_keywords)
        projects = scan_projects(cfg.bridge_root)
        self._send_json(200, {
            "ok": True,
            "hostname": socket.gethostname(),
            "bridge_root": str(cfg.bridge_root),
            "bridge_exists": cfg.bridge_root.is_dir(),
            "dispatch_mode": cfg.dispatch_mode,
            "antigravity_running": hwnd is not None,
            "antigravity_window": win_title,
            "mailer_ready": cfg.mailer_ready,
            "armed_mail_projects": get_armed_mail_projects(),
            "supports_quick_send": True,
            "supports_file_attach": True,
            "max_attach_mb": cfg.max_attach_mb,
            "new_chat_shortcut": cfg.new_chat_shortcut,
            "projects": projects,
        })

    def _handle_preview(self, project: str) -> None:
        cfg = self.server.cfg
        proj_dir = cfg.bridge_root / project.strip()
        latest = resolve_latest_task(proj_dir)
        if latest is None:
            # 检查是否只存在 .gdoc 存根
            to_dir = proj_dir / "to_antigravity"
            gdoc = next(to_dir.glob("*.gdoc"), None) if to_dir.is_dir() else None
            if gdoc is not None:
                self._send_json(200, {
                    "ok": True,
                    "project": project,
                    "filename": gdoc.name,
                    "title": gdoc.stem,
                    "sha256": "--------",
                    "size_bytes": gdoc.stat().st_size,
                    "file_age_sec": max(0, int(time.time() - gdoc.stat().st_mtime)),
                    "is_gdoc_stub": True,
                })
                return
            self._send_json(404, {"ok": False, "message": f"{project} 暂无有效施工单"})
            return

        st = latest.stat()
        self._send_json(200, {
            "ok": True,
            "project": project,
            "filename": latest.name,
            "title": extract_markdown_title(latest),
            "sha256": sha256_file(latest)[:8],
            "size_bytes": st.st_size,
            "file_age_sec": max(0, int(time.time() - st.st_mtime)),
            "is_gdoc_stub": is_gdoc_stub(latest),
            "already_completed": is_task_already_completed(proj_dir, latest),
        })

    def _handle_snapshot(self, project: str) -> None:
        cfg = self.server.cfg
        snap = cfg.bridge_root / project.strip() / "from_antigravity" / "code_snapshot.txt"
        if not snap.is_file() or is_gdoc_stub(snap):
            self._send_json(200, {"ok": True, "exists": False, "size_bytes": 0, "file_age_sec": -1, "preview": ""})
            return
        st = snap.stat()
        text = read_text_tolerant(snap, max_bytes=4096)
        self._send_json(200, {
            "ok": True,
            "exists": True,
            "size_bytes": st.st_size,
            "file_age_sec": max(0, int(time.time() - st.st_mtime)),
            "preview": text[:600],
        })

    def _handle_poke(self) -> None:
        t0 = time.perf_counter()
        req_id = uuid.uuid4().hex[:8]
        length = int(self.headers.get("Content-Length", "0") or "0")
        raw = self.rfile.read(min(length, 65536)) if length > 0 else b"{}"
        try:
            body = json.loads(raw.decode("utf-8"))
        except Exception:
            self._send_json(400, {"ok": False, "message": "JSON 请求体无效"})
            return

        project = str(body.get("project", "NanoMaw")).strip() or "NanoMaw"
        dispatch_type = str(body.get("dispatch_type", "workspace")).strip().lower() or "workspace"
        if dispatch_type not in ("workspace", "lightweight", "quick"):
            dispatch_type = "workspace"
        quick_prompt = str(body.get("quick_prompt", "")).strip()
        new_chat = bool(body.get("new_chat", dispatch_type in ("lightweight", "quick")))
        task_rel_path = str(body.get("task_rel_path", "")).strip()
        force = bool(body.get("force", False))
        send_file = bool(body.get("send_file", False))
        requested_files = str(body.get("requested_files", "")).strip()
        mail_enabled = bool(body.get("mail_enabled", False)) or send_file
        dual_pool = bool(body.get("dual_pool", True))
        cfg = self.server.cfg

        if dispatch_type == "lightweight":
            project = "General"
            os.makedirs(cfg.bridge_root / "General" / "to_antigravity", exist_ok=True)
            os.makedirs(cfg.bridge_root / "General" / "from_antigravity", exist_ok=True)

        with POKE_LOCK:
            if dispatch_type == "quick":
                if not quick_prompt:
                    self._send_json(400, {"ok": False, "message": "随手任务内容不能为空"})
                    return
                prompt_hash = hashlib.sha256(quick_prompt.encode("utf-8")).hexdigest()
                dedup_key = ("quick", prompt_hash)
                now = time.monotonic()
                last_ts = DEDUP_CACHE.get(dedup_key)
                if not force and last_ts is not None and (now - last_ts) < DEDUP_WINDOW_SEC:
                    elapsed_ms = int((time.perf_counter() - t0) * 1000)
                    self._send_json(200, {
                        "ok": True,
                        "status": "skipped_duplicate",
                        "dispatch_type": "quick",
                        "message": "10秒内已派发过相同随手任务",
                        "request_id": req_id,
                        "task_title": quick_prompt[:24],
                        "file_hash": prompt_hash[:8],
                        "antigravity_focused": False,
                        "window_title": "",
                        "elapsed_ms": elapsed_ms,
                    })
                    return

                arm_dual_pool_mail(
                    cfg.bridge_root,
                    "General",
                    "__quick__",
                    mail_enabled=mail_enabled,
                    dual_pool=True,
                    send_file=send_file,
                )
                final_prompt = build_quick_prompt(
                    cfg,
                    quick_prompt,
                    mail_enabled=mail_enabled,
                    send_file=send_file,
                    requested_files=requested_files,
                )

                status, focused, win_title, msg = dispatch_to_antigravity(
                    cfg,
                    final_prompt,
                    new_chat=new_chat,
                    standalone_new_chat=True,
                )
                if status in ("dispatched", "clipboard_staged"):
                    DEDUP_CACHE[dedup_key] = now

                elapsed_ms = int((time.perf_counter() - t0) * 1000)
                http_code = 200 if status != "error" else 500
                self._send_json(http_code, {
                    "ok": status != "error",
                    "status": status,
                    "dispatch_type": "quick",
                    "message": msg,
                    "request_id": req_id,
                    "task_title": quick_prompt[:24],
                    "file_hash": prompt_hash[:8],
                    "antigravity_focused": focused,
                    "window_title": win_title,
                    "elapsed_ms": elapsed_ms,
                })
                return

            resolved, err = resolve_task_for_poke(cfg, project, task_rel_path)
            if err:
                self._send_json(400, {"ok": False, "message": err})
                return
            if resolved is None or not wait_for_stable_file(resolved):
                self._send_json(404, {"ok": False, "message": "未找到稳定落盘的施工单 (等待云盘同步)"})
                return
            if is_gdoc_stub(resolved):
                self._send_json(422, {"ok": False, "message": f"检测到 .gdoc 存根文件 ({resolved.name})，无法直接执行"})
                return

            st = resolved.stat()
            file_hash = sha256_file(resolved)
            file_age = max(0, int(time.time() - st.st_mtime))
            title = extract_markdown_title(resolved)

            dedup_key = (str(resolved), file_hash)
            now = time.monotonic()
            last_ts = DEDUP_CACHE.get(dedup_key)
            already_done = is_task_already_completed(cfg.bridge_root / project, resolved)
            if not force and (already_done or (last_ts is not None and (now - last_ts) < DEDUP_WINDOW_SEC)):
                elapsed_ms = int((time.perf_counter() - t0) * 1000)
                skip_msg = (
                    f"施工单 {resolved.name} 已完工回传，防误触已拦截 (重做请长按 FORCE)"
                    if already_done
                    else f"10秒内已派发过相同施工单 ({resolved.name})"
                )
                self._send_json(200, {
                    "ok": True,
                    "status": "skipped_duplicate",
                    "message": skip_msg,
                    "request_id": req_id,
                    "filename": resolved.name,
                    "resolved_path": str(resolved),
                    "task_title": title,
                    "file_hash": file_hash[:8],
                    "file_age_sec": file_age,
                    "antigravity_focused": False,
                    "window_title": "",
                    "elapsed_ms": elapsed_ms,
                })
                return

            arm_dual_pool_mail(
                cfg.bridge_root,
                project,
                resolved.name,
                mail_enabled=mail_enabled,
                dual_pool=dual_pool,
                send_file=send_file,
            )

            prompt_text = build_workspace_prompt(
                cfg,
                project,
                resolved,
                mail_enabled=mail_enabled,
                send_file=send_file,
                requested_files=requested_files,
            )
            status, focused, win_title, msg = dispatch_to_antigravity(
                cfg,
                prompt_text,
                new_chat=new_chat,
                standalone_new_chat=(dispatch_type == "lightweight"),
            )
            if status in ("dispatched", "clipboard_staged"):
                DEDUP_CACHE[dedup_key] = now

            elapsed_ms = int((time.perf_counter() - t0) * 1000)
            http_code = 200 if status != "error" else 500
            self._send_json(http_code, {
                "ok": status != "error",
                "status": status,
                "dispatch_type": dispatch_type,
                "message": msg,
                "request_id": req_id,
                "filename": resolved.name,
                "resolved_path": str(resolved),
                "task_title": title,
                "file_hash": file_hash[:8],
                "file_age_sec": file_age,
                "antigravity_focused": focused,
                "window_title": win_title,
                "elapsed_ms": elapsed_ms,
            })


def main() -> int:
    parser = argparse.ArgumentParser(description="PokeBridge Windows Listener Gateway")
    parser.add_argument("--test-mail", action="store_true", help="立即发送一封 QQ 测试邮件并退出")
    args = parser.parse_args()

    cfg = GatewayConfig()
    if args.test_mail:
        ok, msg = send_test_mail(cfg)
        print(f"[TEST-MAIL] {'SUCCESS' if ok else 'FAIL'}: {msg}", flush=True)
        return 0 if ok else 1

    mailer = SnapshotMailerThread(cfg)
    mailer.start()

    server = PokeHTTPServer((cfg.host, cfg.port), cfg)
    print(f"[POKEBRIDGE] 监听中: http://{cfg.host}:{cfg.port}", flush=True)
    print(f"[POKEBRIDGE] 桥接目录: {cfg.bridge_root} (exists={cfg.bridge_root.is_dir()})", flush=True)
    print(f"[POKEBRIDGE] 派发模式: {cfg.dispatch_mode} | 新建会话快捷键: {cfg.new_chat_shortcut or '(未设置)'} | QQ邮箱自动汇报: {'已就绪' if cfg.mailer_ready else '待配置授权码'}", flush=True)
    print("[MAIL GATE] 双条件门控已启用：仅当 APP 开关=ON 且项目处于双池派单状态时发信", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[POKEBRIDGE] 正在停止服务...", flush=True)
    finally:
        mailer.stop()
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
