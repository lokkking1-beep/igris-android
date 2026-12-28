#!/usr/bin/env python3
"""IGRIS PC v5.0 — Stark Expo 2026 Hyper-Engine Edition (Portable Zero-Install)."""
import base64
import datetime
import hashlib
import io
import json
import re
import os
import platform
import shutil
import socket
import struct
import sys
import subprocess
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    import psutil
except ImportError:
    psutil = None

PORT = 8765
VERSION = 'v6.7'
RAW_PY_URL = 'https://raw.githubusercontent.com/lokkking1-beep/igris-android/main/pc/igris_pc.py'
CACHE_DIR = os.path.join(os.getenv('LOCALAPPDATA') or os.path.expanduser('~'), 'IGRIS')
HUD_CACHE = os.path.join(CACHE_DIR, 'hud_cache.html')
VER_CACHE = os.path.join(CACHE_DIR, 'hud_version.txt')
SFX_CACHE = os.path.join(CACHE_DIR, 'hud_sfx.mp3')
DOWNLOADS = os.path.join(os.path.expanduser("~"), "Downloads")
BEAM_DIR = os.path.join(DOWNLOADS, "IGRIS_Beam")
SHOTS_DIR = os.path.join(os.path.expanduser("~"), "Pictures", "IGRIS_Screenshots")
MAX_BEAM_BYTES = 50 * 1024 * 1024
IS_WIN = platform.system() == "Windows"
START_TS = time.time()

MEMORY_FILE = os.path.join(CACHE_DIR, "memory.json")
BACKUP_FILE = os.path.join(CACHE_DIR, "phone_backup.json")
MEM_LOCK = threading.Lock()
BACKUP_LOCK = threading.Lock()
AUTOSTART_NAME = "IGRIS_PC"
RUN_KEY_PATH = r"Software\Microsoft\Windows\CurrentVersion\Run"
PHONE_STATE = {"battery": -1, "charging": False, "device": "Phone", "last_seen": 0.0}
PHONE_CALL_STATE = {"active": False, "name": "", "is_spam": False, "state": "IDLE", "label": "", "ts": 0.0}
LAST_NOTIF = {"app": "", "sender": "", "text": "", "time": "", "is_group": False, "label": "", "ts": 0.0, "seq": 0}

STATE = {
    "cpu": 0,
    "ram": 0,
    "disk_gb": 0.0,
    "bat": 100,
    "net_kb": 0.0,
    "last_cmd": "v5.0 boot",
    "last_reply": "Stark Expo Hyper-Engine online",
    "last_seq": 0,
    "wake_seq": 0,
    "eco_fullscreen": False,
    "last_ping": 0.0,
    "theme": "cyan",
    "host": platform.node(),
    "phone": PHONE_STATE,
    "phone_call": PHONE_CALL_STATE,
    "phone_notif": LAST_NOTIF,
}


def _autostart_cmd():
    if getattr(sys, "frozen", False):
        return f'"{sys.executable}"'
    return f'"{sys.executable}" "{os.path.abspath(__file__)}"'


def is_autostart_enabled():
    if not IS_WIN:
        return False
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY_PATH, 0, winreg.KEY_READ) as k:
            val, _t = winreg.QueryValueEx(k, AUTOSTART_NAME)
            return bool(str(val or "").strip())
    except Exception:
        return False


def set_autostart(enabled):
    if not IS_WIN:
        return {"ok": False, "enabled": False, "error": "Windows only", "reply": "Start with Windows sirf Windows PC par supported hai."}
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY_PATH, 0, winreg.KEY_SET_VALUE) as k:
            if enabled:
                winreg.SetValueEx(k, AUTOSTART_NAME, 0, winreg.REG_SZ, _autostart_cmd())
            else:
                try:
                    winreg.DeleteValue(k, AUTOSTART_NAME)
                except FileNotFoundError:
                    pass
        state = bool(enabled)
        return {"ok": True, "enabled": state, "reply": f"Start with Windows {'ON' if state else 'OFF'} kar diya."}
    except Exception as e:
        return {"ok": False, "enabled": is_autostart_enabled(), "error": str(e), "reply": f"Startup toggle error: {e}"}


def _load_brain_unlocked():
    try:
        if os.path.isfile(MEMORY_FILE):
            with open(MEMORY_FILE, "r", encoding="utf-8") as f:
                data = json.load(f) or {}
            tasks = data.get("tasks") if isinstance(data.get("tasks"), list) else []
            mem = data.get("memory") if isinstance(data.get("memory"), list) else []
            return {"tasks": tasks, "memory": mem}
    except Exception:
        pass
    return {"tasks": [], "memory": []}


def _save_brain_unlocked(data):
    os.makedirs(CACHE_DIR, exist_ok=True)
    tmp = MEMORY_FILE + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False, indent=2)
    os.replace(tmp, MEMORY_FILE)


def load_brain():
    with MEM_LOCK:
        return _load_brain_unlocked()


def handle_tasks_action(payload):
    p = payload if isinstance(payload, dict) else {}
    action = str(p.get("action") or "add").strip().lower()
    with MEM_LOCK:
        data = _load_brain_unlocked()
        tasks = data["tasks"]
        if action == "add":
            txt = str(p.get("text") or "").strip()
            if not txt:
                return {"ok": False, "error": "Empty task", "tasks": tasks, "reply": "Task text khaali hai."}
            tid = str(p.get("id") or f"pc_{int(time.time() * 1000)}")
            tasks.insert(0, {"id": tid, "text": txt[:200], "done": bool(p.get("done", False)), "ts": time.time()})
            rep = f"Task added: {txt[:80]}"
        elif action in ("done", "toggle", "complete"):
            tid = str(p.get("id") or "").strip()
            idx = p.get("index")
            target = None
            if tid:
                target = next((t for t in tasks if str(t.get("id")) == tid), None)
            elif idx is not None:
                try:
                    n = int(idx)
                    pending = [t for t in tasks if not t.get("done")]
                    if 1 <= n <= len(pending):
                        target = pending[n - 1]
                    elif 1 <= n <= len(tasks):
                        target = tasks[n - 1]
                except Exception:
                    target = None
            if not target:
                return {"ok": False, "error": "Task not found", "tasks": tasks, "reply": "Task nahi mila."}
            target["done"] = (not bool(target.get("done"))) if action == "toggle" else True
            target["ts"] = time.time()
            rep = f"Task {'done' if target['done'] else 'pending'}: {str(target.get('text', ''))[:60]}"
        elif action in ("delete", "remove"):
            tid = str(p.get("id") or "").strip()
            before = len(tasks)
            tasks[:] = [t for t in tasks if str(t.get("id")) != tid]
            if len(tasks) == before:
                return {"ok": False, "error": "Task not found", "tasks": tasks, "reply": "Task nahi mila."}
            rep = "Task delete ho gaya."
        elif action == "sync":
            incoming = p.get("items") or p.get("tasks") or []
            by_id = {str(t.get("id")): t for t in tasks if t.get("id")}
            for item in incoming if isinstance(incoming, list) else []:
                if not isinstance(item, dict):
                    continue
                txt = str(item.get("text") or "").strip()
                if not txt:
                    continue
                iid = str(item.get("id") or f"ph_{abs(hash(txt))}")
                if iid in by_id:
                    by_id[iid]["text"] = txt[:200]
                    by_id[iid]["done"] = bool(item.get("done", by_id[iid].get("done", False)))
                elif not any(str(t.get("text", "")).strip().lower() == txt.lower() for t in tasks):
                    rec = {"id": iid, "text": txt[:200], "done": bool(item.get("done", False)), "ts": time.time()}
                    tasks.append(rec)
                    by_id[iid] = rec
            data["tasks"] = tasks[:150]
            rep = f"Tasks synced ({len(data['tasks'])})"
        else:
            return {"ok": False, "error": f"Unknown action: {action}", "tasks": tasks}
        data["tasks"] = tasks[:150]
        _save_brain_unlocked(data)
        return {"ok": True, "tasks": data["tasks"], "reply": rep}


def handle_memory_action(payload):
    p = payload if isinstance(payload, dict) else {}
    action = str(p.get("action") or "add").strip().lower()
    with MEM_LOCK:
        data = _load_brain_unlocked()
        mem = data["memory"]
        if action in ("add", "save"):
            txt = str(p.get("text") or "").strip()
            if not txt:
                return {"ok": False, "error": "Empty fact", "memory": mem, "reply": "Fact khaali hai."}
            if not any(str(m.get("text", "")).strip().lower() == txt.lower() for m in mem):
                mid = str(p.get("id") or f"m_{int(time.time() * 1000)}")
                mem.insert(0, {"id": mid, "text": txt[:300], "ts": time.time()})
            rep = f"Yaad rakh liya: {txt[:80]}"
        elif action in ("delete", "forget", "remove"):
            mid = str(p.get("id") or "").strip()
            mtxt = str(p.get("text") or "").strip().lower()
            before = len(mem)
            mem[:] = [m for m in mem if (mid and str(m.get("id")) != mid) or (not mid and mtxt and mtxt not in str(m.get("text", "")).lower())]
            if not mid and not mtxt:
                return {"ok": False, "error": "Missing id/text", "memory": mem}
            if len(mem) == before:
                return {"ok": False, "error": "Fact not found", "memory": mem, "reply": "Memory fact nahi mila."}
            rep = "Memory fact hata diya."
        elif action == "sync":
            incoming = p.get("items") or p.get("memory") or []
            seen_ids = {str(m.get("id")) for m in mem if m.get("id")}
            seen_txt = {str(m.get("text", "")).strip().lower() for m in mem}
            for item in incoming if isinstance(incoming, list) else []:
                if not isinstance(item, dict):
                    continue
                txt = str(item.get("text") or "").strip()
                if not txt:
                    continue
                iid = str(item.get("id") or f"pm_{abs(hash(txt))}")
                if iid not in seen_ids and txt.lower() not in seen_txt:
                    mem.append({"id": iid, "text": txt[:300], "ts": time.time()})
                    seen_ids.add(iid)
                    seen_txt.add(txt.lower())
            rep = f"Memory synced ({len(mem)})"
        else:
            return {"ok": False, "error": f"Unknown action: {action}", "memory": mem}
        data["memory"] = mem[:200]
        _save_brain_unlocked(data)
        return {"ok": True, "memory": data["memory"], "reply": rep}


def update_phone_status(payload):
    p = payload if isinstance(payload, dict) else {}
    try:
        bat = int(p.get("battery", PHONE_STATE["battery"]))
    except Exception:
        bat = PHONE_STATE["battery"]
    PHONE_STATE["battery"] = max(-1, min(100, bat))
    PHONE_STATE["charging"] = bool(p.get("charging", False))
    dev = str(p.get("device") or PHONE_STATE["device"] or "Phone").strip()[:60]
    PHONE_STATE["device"] = dev
    PHONE_STATE["last_seen"] = time.time()
    return {"ok": True, "phone": PHONE_STATE}


def update_phone_call(payload):
    p = payload if isinstance(payload, dict) else {}
    call_state = str(p.get("state") or "IDLE").strip().upper()
    if call_state not in ("RINGING", "OFFHOOK", "IDLE"):
        call_state = "IDLE"
    name = str(p.get("name") or "Unknown").strip()[:48] or "Unknown"
    is_spam = bool(p.get("is_spam", False))
    PHONE_CALL_STATE["state"] = call_state
    PHONE_CALL_STATE["name"] = name
    PHONE_CALL_STATE["is_spam"] = is_spam
    PHONE_CALL_STATE["ts"] = time.time()
    if call_state == "RINGING":
        label = "⚠️ Spam Call" if is_spam else f"📞 {name} calling..."
        PHONE_CALL_STATE["active"] = True
        PHONE_CALL_STATE["label"] = label
        STATE["last_reply"] = label
        STATE["last_seq"] = STATE.get("last_seq", 0) + 1
    else:
        PHONE_CALL_STATE["active"] = False
        PHONE_CALL_STATE["label"] = ""
    return {"ok": True, "phone_call": PHONE_CALL_STATE}


SENSITIVE_NOTIF_RE = re.compile(
    r"(\botp\b|one[\s-]?time|verification\s+code|passcode|\bpassword\b|\bcvv\b|"
    r"\bpin\b\s*[:#-]?\s*\d{4,8}|debited|credited|debit\s+card|credit\s+card|"
    r"upi\s+ref|bank\s+txn|net\s*banking|account\s+balance|txn\s+alert)",
    re.I,
)
ALLOWED_MIRROR_APPS = {"com.whatsapp", "com.whatsapp.w4b", "whatsapp", "whatsapp business"}
BACKUP_SECRET_KEY_RE = re.compile(
    r"(api[_-]?key|secret|token|password|passwd|auth|groq[_-]?key|gemini[_-]?key|openai[_-]?key|bearer|cookie|credential)",
    re.I,
)
BACKUP_SECRET_VAL_RE = re.compile(r"\b(?:gsk_[A-Za-z0-9_-]{12,}|AIza[A-Za-z0-9_-]{12,}|sk-[A-Za-z0-9_-]{16,})\b")


def is_sensitive_notif(sender, text):
    combined = f"{sender or ''} {text or ''}".strip()
    if not combined:
        return True
    if SENSITIVE_NOTIF_RE.search(combined):
        return True
    if re.search(r"\b(?:pin|otp|code)\b[^\d]{0,12}\d{4,8}", combined, re.I):
        return True
    return False


def update_phone_notif(payload):
    p = payload if isinstance(payload, dict) else {}
    app = str(p.get("app") or "").strip()[:60]
    sender = re.sub(r"\s+", " ", str(p.get("sender") or "")).strip()[:48]
    text = re.sub(r"\s+", " ", str(p.get("text") or "")).strip()[:160]
    ts_str = str(p.get("time") or "").strip()[:24] or datetime.datetime.now().strftime("%H:%M")
    is_group = bool(p.get("is_group", False))
    if app.lower() not in ALLOWED_MIRROR_APPS:
        return {"ok": False, "ignored": True, "reason": "app_not_allowed"}
    if not sender and not text:
        return {"ok": False, "ignored": True, "reason": "empty"}
    if is_sensitive_notif(sender, text):
        return {"ok": False, "ignored": True, "reason": "sensitive_filtered"}
    display_sender = sender or "WhatsApp"
    snippet = (text[:26] + "…") if len(text) > 27 else text
    label = f"💬 {display_sender}: {snippet}" if snippet else f"💬 {display_sender}"
    LAST_NOTIF.update({
        "app": app,
        "sender": display_sender,
        "text": text,
        "time": ts_str,
        "is_group": is_group,
        "label": label,
        "ts": time.time(),
        "seq": int(LAST_NOTIF.get("seq", 0)) + 1,
    })
    STATE["last_cmd"] = "WhatsApp"
    STATE["last_reply"] = label
    STATE["last_seq"] = STATE.get("last_seq", 0) + 1
    return {"ok": True, "notif": dict(LAST_NOTIF)}


def get_last_notif_reply():
    if not LAST_NOTIF.get("sender") and not LAST_NOTIF.get("text"):
        return "Abhi koi mirrored WhatsApp message nahi hai."
    sender = LAST_NOTIF.get("sender") or "WhatsApp"
    text = LAST_NOTIF.get("text") or ""
    tstr = LAST_NOTIF.get("time") or ""
    if text:
        return f"{sender} ka message ({tstr}): {text}" if tstr else f"{sender} ka message: {text}"
    return f"{sender} ka naya message aaya tha."


def strip_secrets(obj):
    if isinstance(obj, dict):
        clean = {}
        for k, v in obj.items():
            ks = str(k)
            if BACKUP_SECRET_KEY_RE.search(ks):
                continue
            clean[ks] = strip_secrets(v)
        return clean
    if isinstance(obj, list):
        return [strip_secrets(x) for x in obj]
    if isinstance(obj, str):
        if BACKUP_SECRET_VAL_RE.search(obj):
            return ""
        return obj
    return obj


def save_phone_backup(payload):
    if not isinstance(payload, dict):
        return {"ok": False, "error": "Backup payload must be a JSON object"}
    sanitized = strip_secrets(payload)
    saved_at = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")
    envelope = {
        "schema": "igris-phone-backup-v1",
        "saved_at": saved_at,
        "data": sanitized,
    }
    with BACKUP_LOCK:
        os.makedirs(CACHE_DIR, exist_ok=True)
        tmp_path = BACKUP_FILE + ".tmp"
        with open(tmp_path, "w", encoding="utf-8") as f:
            json.dump(envelope, f, indent=2, ensure_ascii=False)
            f.flush()
            try:
                os.fsync(f.fileno())
            except Exception:
                pass
        os.replace(tmp_path, BACKUP_FILE)
    return {"ok": True, "saved_at": saved_at, "path": os.path.basename(BACKUP_FILE)}


def load_phone_backup():
    with BACKUP_LOCK:
        if not os.path.isfile(BACKUP_FILE):
            return {"ok": False, "error": "No backup found on PC", "reply": "PC par abhi koi backup saved nahi hai."}
        try:
            with open(BACKUP_FILE, "r", encoding="utf-8") as f:
                env = json.load(f) or {}
            if isinstance(env.get("data"), dict):
                env["data"] = strip_secrets(env["data"])
            return {"ok": True, "backup": env}
        except Exception as e:
            return {"ok": False, "error": str(e), "reply": f"Backup read error: {e}"}


CHESS_JOURNAL_FILE = os.path.join(CACHE_DIR, "chess_journal.json")
CHESS_LOCK = threading.Lock()
CHESS_MAX_GAMES = 100
CHESS_MAX_PLIES = 120
CHESS_MAT = {"p": 100, "n": 320, "b": 330, "r": 500, "q": 900, "k": 0}
CHESS_START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"


def find_stockfish_binary():
    candidates = [
        shutil.which("stockfish"),
        os.path.join(CACHE_DIR, "stockfish.exe"),
        os.path.join(CACHE_DIR, "stockfish"),
        os.path.join(DOWNLOADS, "stockfish.exe"),
        os.path.join(DOWNLOADS, "stockfish"),
    ]
    for c in candidates:
        if c and os.path.isfile(c):
            return c
    for folder in (CACHE_DIR, DOWNLOADS):
        try:
            if os.path.isdir(folder):
                for fn in os.listdir(folder):
                    if fn.lower().startswith("stockfish") and (fn.lower().endswith(".exe") or "." not in fn):
                        fp = os.path.join(folder, fn)
                        if os.path.isfile(fp):
                            return fp
        except OSError:
            pass
    return None


def _chess_parse_fen_grid(fen):
    parts = str(fen or "").strip().split()
    if len(parts) < 2:
        return None
    ranks = parts[0].split("/")
    if len(ranks) != 8:
        return None
    grid = [[None] * 8 for _ in range(8)]
    wk = bk = 0
    for r, row in enumerate(ranks):
        f = 0
        for ch in row:
            if ch in "12345678":
                f += int(ch)
            elif ch in "pnbrqkPNBRQK":
                if f > 7:
                    return None
                grid[r][f] = ch
                if ch == "K":
                    wk += 1
                elif ch == "k":
                    bk += 1
                f += 1
            else:
                return None
        if f != 8:
            return None
    if wk != 1 or bk != 1 or parts[1] not in ("w", "b"):
        return None
    return grid, parts[1], (parts[2] if len(parts) >= 3 else "-")


def _chess_grid_to_fen(grid, turn, castle="-", ep="-", half=0, full=1):
    rows = []
    for r in range(8):
        empty = 0
        s = []
        for f in range(8):
            pc = grid[r][f]
            if pc is None:
                empty += 1
            else:
                if empty:
                    s.append(str(empty))
                    empty = 0
                s.append(pc)
        if empty:
            s.append(str(empty))
        rows.append("".join(s))
    return f"{'/'.join(rows)} {turn} {castle or '-'} {ep or '-'} {half} {full}"


def _chess_sq_attacked(grid, tr, tf, by_white):
    # Pawn
    pr = tr + (1 if by_white else -1)
    pawn = "P" if by_white else "p"
    if 0 <= pr < 8:
        for df in (-1, 1):
            pf = tf + df
            if 0 <= pf < 8 and grid[pr][pf] == pawn:
                return True
    # Knight
    kn = "N" if by_white else "n"
    for dr, df in ((-2, -1), (-2, 1), (-1, -2), (-1, 2), (1, -2), (1, 2), (2, -1), (2, 1)):
        nr, nf = tr + dr, tf + df
        if 0 <= nr < 8 and 0 <= nf < 8 and grid[nr][nf] == kn:
            return True
    # King
    kg = "K" if by_white else "k"
    for dr in (-1, 0, 1):
        for df in (-1, 0, 1):
            if dr == 0 and df == 0:
                continue
            nr, nf = tr + dr, tf + df
            if 0 <= nr < 8 and 0 <= nf < 8 and grid[nr][nf] == kg:
                return True
    # Sliders
    rk, bs, qn = ("R", "B", "Q") if by_white else ("r", "b", "q")
    for dr, df in ((-1, 0), (1, 0), (0, -1), (0, 1)):
        nr, nf = tr + dr, tf + df
        while 0 <= nr < 8 and 0 <= nf < 8:
            pc = grid[nr][nf]
            if pc is not None:
                if pc in (rk, qn):
                    return True
                break
            nr += dr
            nf += df
    for dr, df in ((-1, -1), (-1, 1), (1, -1), (1, 1)):
        nr, nf = tr + dr, tf + df
        while 0 <= nr < 8 and 0 <= nf < 8:
            pc = grid[nr][nf]
            if pc is not None:
                if pc in (bs, qn):
                    return True
                break
            nr += dr
            nf += df
    return False


def _chess_eval_fen_fallback(fen):
    """Lightweight pure-Python evaluator (White perspective centipawns) + weakness tag."""
    parsed = _chess_parse_fen_grid(fen)
    if not parsed:
        return None
    grid, turn, _castle = parsed
    score = 0
    hanging_tag = ""
    for r in range(8):
        for f in range(8):
            pc = grid[r][f]
            if pc is None:
                continue
            is_w = pc.isupper()
            pt = pc.lower()
            val = CHESS_MAT[pt]
            # Center & advancement bonuses
            center = 18 if (r in (3, 4) and f in (3, 4)) else (8 if (r in (2, 3, 4, 5) and f in (2, 3, 4, 5)) else 0)
            adv = (6 - r) * 6 if (pt == "p" and is_w) else ((r - 1) * 6 if (pt == "p" and not is_w) else 0)
            total = val + center + adv
            if pt != "k":
                atk_opp = _chess_sq_attacked(grid, r, f, not is_w)
                def_own = _chess_sq_attacked(grid, r, f, is_w)
                if atk_opp and not def_own:
                    total -= val // 3
                    if pt in ("q", "r", "b", "n"):
                        sq = f"{'abcdefgh'[f]}{8 - r}"
                        hanging_tag = f"hanging_piece:{sq}"
            score += total if is_w else -total
    # Simple back-rank vulnerability note
    weakness = hanging_tag
    if not weakness:
        for is_w, br, sr in ((True, 7, 6), (False, 0, 1)):
            kg = "K" if is_w else "k"
            kf = next((f for f in range(8) if grid[br][f] == kg), -1)
            if kf >= 0:
                blocked = all(grid[sr][nf] is not None for nf in range(max(0, kf - 1), min(8, kf + 2)))
                if blocked and _chess_sq_attacked(grid, br, max(0, kf - 1), not is_w):
                    weakness = "back_rank"
                    break
    return score, weakness


def _chess_apply_san(grid, turn, san):
    """Minimal pure-Python SAN mover for PGN post-game review."""
    s = re.sub(r"[+#!?]+$", "", str(san or "").strip())
    if not s:
        return None
    is_w = (turn == "w")
    if s in ("O-O", "0-0"):
        r = 7 if is_w else 0
        grid[r][4] = None
        grid[r][7] = None
        grid[r][6] = "K" if is_w else "k"
        grid[r][5] = "R" if is_w else "r"
        return f"e{8 - r}g{8 - r}"
    if s in ("O-O-O", "0-0-0"):
        r = 7 if is_w else 0
        grid[r][4] = None
        grid[r][0] = None
        grid[r][2] = "K" if is_w else "k"
        grid[r][3] = "R" if is_w else "r"
        return f"e{8 - r}c{8 - r}"
    promo = None
    if "=" in s:
        s, promo_ch = s.split("=", 1)
        promo = promo_ch[:1].upper() if is_w else promo_ch[:1].lower()
    is_cap = "x" in s
    s_clean = s.replace("x", "")
    if len(s_clean) < 2:
        return None
    dest = s_clean[-2:]
    if dest[0] not in "abcdefgh" or dest[1] not in "12345678":
        return None
    tr, tf = 8 - int(dest[1]), ord(dest[0]) - ord("a")
    prefix = s_clean[:-2]
    if prefix and prefix[0] in "NBRQK":
        pt = prefix[0]
        dis = prefix[1:]
    else:
        pt = "P"
        dis = prefix
    target_ch = pt if is_w else pt.lower()
    dis_file = next((ord(c) - ord("a") for c in dis if c in "abcdefgh"), None)
    dis_rank = next((8 - int(c) for c in dis if c in "12345678"), None)
    for r in range(8):
        for f in range(8):
            if grid[r][f] != target_ch:
                continue
            if dis_file is not None and f != dis_file:
                continue
            if dis_rank is not None and r != dis_rank:
                continue
            dr, df = tr - r, tf - f
            ok = False
            if pt == "P":
                step = -1 if is_w else 1
                start_r = 6 if is_w else 1
                if not is_cap and df == 0 and grid[tr][tf] is None:
                    if dr == step:
                        ok = True
                    elif dr == 2 * step and r == start_r and grid[r + step][f] is None:
                        ok = True
                elif is_cap and abs(df) == 1 and dr == step:
                    if grid[tr][tf] is not None:
                        ok = True
            elif pt == "N":
                ok = (abs(dr), abs(df)) in ((1, 2), (2, 1))
            elif pt == "K":
                ok = max(abs(dr), abs(df)) == 1
            elif pt in ("B", "R", "Q"):
                if pt == "B" and abs(dr) != abs(df):
                    continue
                if pt == "R" and dr != 0 and df != 0:
                    continue
                if pt == "Q" and abs(dr) != abs(df) and dr != 0 and df != 0:
                    continue
                sr = 0 if dr == 0 else (1 if dr > 0 else -1)
                sf = 0 if df == 0 else (1 if df > 0 else -1)
                cr, cf = r + sr, f + sf
                clear = True
                while (cr, cf) != (tr, tf):
                    if grid[cr][cf] is not None:
                        clear = False
                        break
                    cr += sr
                    cf += sf
                ok = clear
            if ok:
                grid[r][f] = None
                grid[tr][tf] = promo or target_ch
                uci = f"{'abcdefgh'[f]}{8 - r}{'abcdefgh'[tf]}{8 - tr}"
                if promo:
                    uci += promo.lower()
                return uci
    return None


def _extract_fens_from_pgn(pgn_text):
    raw = str(pgn_text or "")[:25000]
    body = re.sub(r"\[[^\]]*\]", " ", raw)
    body = re.sub(r"\{[^}]*\}", " ", body)
    body = re.sub(r"\([^)]*\)", " ", body)
    tokens = []
    for tok in body.split():
        if re.match(r"^\d+\.+$", tok) or tok in ("1-0", "0-1", "1/2-1/2", "*"):
            continue
        tok = re.sub(r"^\d+\.+", "", tok).strip()
        if tok:
            tokens.append(tok)
    grid, turn, _ = _chess_parse_fen_grid(CHESS_START_FEN)
    fens = [CHESS_START_FEN]
    moves = []
    full = 1
    for san in tokens[:CHESS_MAX_PLIES]:
        uci = _chess_apply_san(grid, turn, san)
        if not uci:
            break
        moves.append((san, uci))
        next_turn = "b" if turn == "w" else "w"
        if next_turn == "w":
            full += 1
        turn = next_turn
        fens.append(_chess_grid_to_fen(grid, turn, "-", "-", 0, full))
    return fens, moves


def _stockfish_eval_fens(bin_path, fens, movetime_ms=80):
    proc = subprocess.Popen(
        [bin_path],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        bufsize=1,
    )
    evals = []
    try:
        proc.stdin.write("uci\nisready\n")
        proc.stdin.flush()
        while True:
            ln = proc.stdout.readline()
            if not ln or "readyok" in ln:
                break
        for fen in fens:
            parts = fen.split()
            turn_w = (len(parts) < 2 or parts[1] == "w")
            proc.stdin.write(f"position fen {fen}\ngo movetime {movetime_ms}\n")
            proc.stdin.flush()
            score_cp = 0
            best = ""
            while True:
                ln = proc.stdout.readline()
                if not ln:
                    break
                m_cp = re.search(r"score cp (-?\d+)", ln)
                m_mt = re.search(r"score mate (-?\d+)", ln)
                if m_mt:
                    mv = int(m_mt.group(1))
                    score_cp = (10000 - abs(mv) * 10) * (1 if mv > 0 else -1)
                elif m_cp:
                    score_cp = int(m_cp.group(1))
                if ln.startswith("bestmove "):
                    best = ln.split()[1].strip()
                    break
            evals.append((score_cp if turn_w else -score_cp, best))
    finally:
        try:
            proc.stdin.write("quit\n")
            proc.stdin.flush()
        except Exception:
            pass
        try:
            proc.terminate()
        except Exception:
            pass
    return evals


def _load_chess_journal_unlocked():
    try:
        if os.path.isfile(CHESS_JOURNAL_FILE):
            with open(CHESS_JOURNAL_FILE, "r", encoding="utf-8") as f:
                data = json.load(f) or {}
            if isinstance(data.get("games"), list) and isinstance(data.get("weaknesses"), dict):
                return data
    except Exception:
        pass
    return {"games": [], "weaknesses": {}, "puzzles": []}


def _save_chess_journal_unlocked(data):
    os.makedirs(CACHE_DIR, exist_ok=True)
    data["games"] = list(data.get("games") or [])[-CHESS_MAX_GAMES:]
    data["puzzles"] = list(data.get("puzzles") or [])[-150:]
    tmp_path = CHESS_JOURNAL_FILE + ".tmp"
    with open(tmp_path, "w", encoding="utf-8") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
        f.flush()
        try:
            os.fsync(f.fileno())
        except Exception:
            pass
    os.replace(tmp_path, CHESS_JOURNAL_FILE)


def get_chess_puzzles():
    with CHESS_LOCK:
        j = _load_chess_journal_unlocked()
    return {
        "ok": True,
        "weaknesses": j.get("weaknesses") or {},
        "puzzles": list(reversed(j.get("puzzles") or []))[:40],
        "games_count": len(j.get("games") or []),
    }


def get_chess_journal():
    with CHESS_LOCK:
        j = _load_chess_journal_unlocked()
    return {
        "ok": True,
        "games_count": len(j.get("games") or []),
        "weaknesses": j.get("weaknesses") or {},
        "recent_games": list(reversed(j.get("games") or []))[:20],
        "puzzles_count": len(j.get("puzzles") or []),
    }


def review_chess_game(payload):
    import math
    p = payload if isinstance(payload, dict) else {}
    fens_in = p.get("fens")
    pgn = str(p.get("pgn") or "").strip()
    moves_meta = []
    if isinstance(fens_in, list) and fens_in:
        fens = [str(x).strip() for x in fens_in[:CHESS_MAX_PLIES + 1] if _chess_parse_fen_grid(x)]
        if len(fens) < 2:
            return {"ok": False, "error": "Need at least 2 valid FEN positions"}
    elif pgn:
        fens, moves_meta = _extract_fens_from_pgn(pgn)
        if len(fens) < 2:
            return {"ok": False, "error": "Could not parse valid chess moves from PGN"}
    else:
        return {"ok": False, "error": "Provide pgn or fens list"}

    sf_bin = find_stockfish_binary()
    engine_name = "python-fallback"
    note = "Stockfish binary missing — built-in lightweight evaluator used."
    eval_graph = []
    best_moves = []
    weak_tags = []

    if sf_bin:
        try:
            sf_res = _stockfish_eval_fens(sf_bin, fens)
            eval_graph = [e[0] for e in sf_res]
            best_moves = [e[1] for e in sf_res]
            weak_tags = [(_chess_eval_fen_fallback(f) or (0, ""))[1] for f in fens]
            engine_name = "stockfish"
            note = f"Analyzed with Stockfish ({os.path.basename(sf_bin)})."
        except Exception as e:
            note = f"Stockfish error ({e}) — Python fallback used."
            sf_bin = None

    if not sf_bin:
        for f in fens:
            ev = _chess_eval_fen_fallback(f) or (0, "")
            eval_graph.append(ev[0])
            best_moves.append("")
            weak_tags.append(ev[1])

    counts = {"brilliant": 0, "best": 0, "good": 0, "inaccuracy": 0, "mistake": 0, "blunder": 0}
    losses = []
    missed_tactics = []
    new_puzzles = []
    weak_delta = {}

    for i in range(len(fens) - 1):
        mover_is_w = (fens[i].split()[1] == "w")
        before = eval_graph[i]
        after = eval_graph[i + 1]
        cp_loss = (before - after) if mover_is_w else (after - before)
        cp_loss_pos = max(0, cp_loss)
        losses.append(min(1000, cp_loss_pos))
        san_lbl = moves_meta[i][0] if i < len(moves_meta) else f"ply {i + 1}"
        if cp_loss <= -150 and after * (1 if mover_is_w else -1) > 120:
            counts["brilliant"] += 1
        elif cp_loss_pos <= 10:
            counts["best"] += 1
        elif cp_loss_pos <= 50:
            counts["good"] += 1
        elif cp_loss_pos <= 120:
            counts["inaccuracy"] += 1
        elif cp_loss_pos <= 250:
            counts["mistake"] += 1
            if i < 12:
                weak_delta["opening_mistake"] = weak_delta.get("opening_mistake", 0) + 1
            missed_tactics.append({"ply": i + 1, "move": san_lbl, "type": "mistake", "cp_loss": cp_loss_pos, "best": best_moves[i], "fen": fens[i]})
        else:
            counts["blunder"] += 1
            wtag = weak_tags[i + 1] or ("opening_mistake" if i < 12 else "missed_tactic")
            if wtag.startswith("hanging_piece"):
                wkey = "hanging_piece"
            else:
                wkey = wtag
            weak_delta[wkey] = weak_delta.get(wkey, 0) + 1
            weak_delta["blunder"] = weak_delta.get("blunder", 0) + 1
            entry = {
                "ply": i + 1,
                "move": san_lbl,
                "type": "blunder",
                "cp_loss": cp_loss_pos,
                "best": best_moves[i],
                "fen": fens[i],
                "tag": wkey,
            }
            missed_tactics.append(entry)
            new_puzzles.append({
                "id": f"pz_{int(time.time())}_{i + 1}",
                "fen": fens[i],
                "played": san_lbl,
                "best": best_moves[i] or "",
                "cp_loss": cp_loss_pos,
                "tag": wkey,
                "prompt": f"Find better than {san_lbl} (avoid {wkey.replace('_', ' ')})",
            })

    avg_loss = sum(losses) / len(losses) if losses else 0.0
    accuracy = round(max(0.0, min(100.0, 103.1668 * math.exp(-0.04354 * avg_loss) - 3.1669)), 1)
    saved_at = datetime.datetime.now(datetime.timezone.utc).replace(microsecond=0).isoformat().replace("+00:00", "Z")

    record = {
        "saved_at": saved_at,
        "engine": engine_name,
        "plies": len(fens) - 1,
        "accuracy_pct": accuracy,
        "counts": counts,
        "top_missed_count": len(missed_tactics),
    }
    with CHESS_LOCK:
        journal = _load_chess_journal_unlocked()
        journal.setdefault("games", []).append(record)
        wmap = journal.setdefault("weaknesses", {})
        for k, v in weak_delta.items():
            wmap[k] = int(wmap.get(k, 0)) + int(v)
        if new_puzzles:
            journal.setdefault("puzzles", []).extend(new_puzzles[:10])
        _save_chess_journal_unlocked(journal)

    return {
        "ok": True,
        "engine": engine_name,
        "note": note,
        "saved_at": saved_at,
        "accuracy_pct": accuracy,
        "counts": counts,
        "eval_graph": eval_graph,
        "top_missed_tactics": missed_tactics[:8],
        "puzzles_added": min(10, len(new_puzzles)),
    }


def open_system_mode():
    url = f"http://127.0.0.1:{PORT}/?shell=1"
    if IS_WIN:
        candidates = [
            shutil.which("msedge"),
            shutil.which("chrome"),
            r"C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe",
            r"C:\Program Files\Microsoft\Edge\Application\msedge.exe",
            r"C:\Program Files\Google\Chrome\Application\chrome.exe",
            r"C:\Program Files (x86)\Google\Chrome\Application\chrome.exe",
        ]
        for exe in candidates:
            if exe and os.path.isfile(exe):
                try:
                    subprocess.Popen([exe, f"--app={url}", "--start-fullscreen"])
                    return "IGRIS System Mode launched!"
                except Exception:
                    pass
    try:
        webbrowser.open(url)
    except Exception:
        pass
    return "IGRIS System Mode opened in browser!"


def launch_antigravity_safe():
    if IS_WIN:
        for path in (
            shutil.which("antigravity"),
            os.path.join(os.getenv("LOCALAPPDATA") or "", "Programs", "Antigravity", "Antigravity.exe"),
        ):
            if path and os.path.isfile(path):
                try:
                    subprocess.Popen([path])
                    return "Antigravity launched!"
                except Exception:
                    pass
    return "Antigravity installed nahi mila."


def local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def win_stats_fallback():
    """Zero-dependency Windows CPU/RAM/Disk/Battery sampler when psutil is absent."""
    cpu, ram, disk_gb, bat = STATE["cpu"], STATE["ram"], STATE["disk_gb"], STATE["bat"]
    try:
        disk_gb = round(shutil.disk_usage("C:\\").free / (1024 ** 3), 1)
    except Exception:
        pass
    try:
        ps = (
            "$os=Get-CimInstance Win32_OperatingSystem;"
            "$ram=[math]::Round((($os.TotalVisibleMemorySize-$os.FreePhysicalMemory)/$os.TotalVisibleMemorySize)*100);"
            "$cpu=(Get-CimInstance Win32_Processor | Measure-Object -Property LoadPercentage -Average).Average;"
            "$b=(Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue | Select-Object -First 1).EstimatedChargeRemaining;"
            "if(-not $b){$b=100};"
            "Write-Output \"$cpu|$ram|$b\""
        )
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
            timeout=3,
            stderr=subprocess.DEVNULL,
        ).decode("utf-8", "ignore").strip()
        parts = out.split("|")
        if len(parts) >= 3:
            cpu = int(float(parts[0] or 0))
            ram = int(float(parts[1] or 0))
            bat = int(float(parts[2] or 100))
    except Exception:
        pass
    return cpu, ram, disk_gb, bat


def stats_loop():
    last_net = psutil.net_io_counters() if psutil else None
    while True:
        try:
            if psutil:
                STATE["cpu"] = int(psutil.cpu_percent(interval=None))
                STATE["ram"] = int(psutil.virtual_memory().percent)
                root = "C:\\" if IS_WIN else "/"
                STATE["disk_gb"] = round(psutil.disk_usage(root).free / (1024 ** 3), 1)
                b = psutil.sensors_battery()
                STATE["bat"] = int(b.percent) if b else 100
                cur = psutil.net_io_counters()
                if last_net:
                    STATE["net_kb"] = round(max(0, cur.bytes_recv - last_net.bytes_recv) / 1024 / 2, 1)
                last_net = cur
            elif IS_WIN:
                c, r, d, b = win_stats_fallback()
                STATE["cpu"], STATE["ram"], STATE["disk_gb"], STATE["bat"] = c, r, d, b
                STATE["net_kb"] = round(12 + (c * 0.4), 1)
        except Exception:
            pass
        time.sleep(2.5 if psutil else 15.0)


def list_downloads():
    out = []
    try:
        if os.path.isdir(DOWNLOADS):
            for name in sorted(
                os.listdir(DOWNLOADS),
                key=lambda n: os.path.getmtime(os.path.join(DOWNLOADS, n)),
                reverse=True,
            )[:16]:
                fp = os.path.join(DOWNLOADS, name)
                if os.path.isfile(fp):
                    sz = os.path.getsize(fp)
                    out.append({"name": name, "size": f"{sz/1048576:.1f} MB" if sz >= 1048576 else f"{max(1, sz//1024)} KB"})
    except Exception:
        pass
    return out


def clean_downloads():
    if not os.path.isdir(DOWNLOADS):
        return "Downloads not found"
    groups = {
        "Images": (".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp"),
        "Docs": (".pdf", ".doc", ".docx", ".txt", ".md", ".xlsx", ".csv", ".pptx"),
        "Videos": (".mp4", ".mkv", ".mov", ".avi", ".webm"),
        "Apps": (".exe", ".msi", ".apk", ".zip", ".rar", ".7z"),
        "Audio": (".mp3", ".wav", ".flac", ".m4a"),
    }
    moved = 0
    for name in list(os.listdir(DOWNLOADS)):
        src = os.path.join(DOWNLOADS, name)
        if not os.path.isfile(src):
            continue
        ext = os.path.splitext(name)[1].lower()
        dest = next((k for k, exts in groups.items() if ext in exts), None)
        if not dest:
            continue
        os.makedirs(os.path.join(DOWNLOADS, dest), exist_ok=True)
        try:
            shutil.move(src, os.path.join(DOWNLOADS, dest, name))
            moved += 1
        except Exception:
            pass
    return f"Sorted {moved} file(s)"


def press_vk(code_hex, times=1):
    if not IS_WIN:
        return
    count = max(1, min(60, int(times)))
    try:
        ps = (
            "$sig='[DllImport(\"user32.dll\")] public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);';"
            "$t=Add-Type -MemberDefinition $sig -Name 'K' -Namespace 'W' -PassThru;"
            f"1..{count}|ForEach-Object{{$t::keybd_event({code_hex},0,0,[UIntPtr]::Zero);$t::keybd_event({code_hex},0,2,[UIntPtr]::Zero)}}"
        )
        subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
    except Exception:
        pass


def get_clipboard():
    if not IS_WIN:
        return {"ok": False, "error": "Clipboard supported on Windows only", "reply": "Clipboard sirf Windows PC par supported hai."}
    try:
        res = subprocess.run(
            ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", "[Console]::OutputEncoding=[Text.Encoding]::UTF8; Get-Clipboard -Raw"],
            capture_output=True, text=True, encoding="utf-8", errors="ignore", timeout=6
        )
        txt = (res.stdout or "").rstrip("\r\n")
        return {"ok": True, "text": txt, "length": len(txt), "reply": f"PC clipboard: {txt[:120]}" if txt else "PC clipboard khaali hai."}
    except Exception as e:
        return {"ok": False, "error": str(e), "reply": "PC clipboard read failed."}


def set_clipboard(text):
    if not IS_WIN:
        return {"ok": False, "error": "Clipboard supported on Windows only", "reply": "Clipboard sirf Windows PC par supported hai."}
    val = str(text or "")
    try:
        subprocess.run(
            ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", "[Console]::InputEncoding=[Text.Encoding]::UTF8; Set-Clipboard -Value ([Console]::In.ReadToEnd())"],
            input=val, text=True, encoding="utf-8", capture_output=True, timeout=6, check=True
        )
        return {"ok": True, "length": len(val), "reply": f"Clipboard PC par paste ready ({len(val)} chars)."}
    except Exception as e:
        return {"ok": False, "error": str(e), "reply": "PC clipboard set failed."}


def safe_open_url(url):
    u = str(url or "").strip()
    if not re.match(r"^https?://\S+$", u, re.I):
        return {"ok": False, "error": "Only http:// or https:// URLs allowed", "reply": "Valid http/https link nahi mila."}
    try:
        webbrowser.open(u)
        STATE["last_reply"] = f"Link opened: {u[:48]}"
        STATE["last_seq"] = STATE.get("last_seq", 0) + 1
        STATE["last_ping"] = time.time()
        return {"ok": True, "url": u, "reply": "Done boss, link PC par khol diya."}
    except Exception as e:
        return {"ok": False, "error": str(e), "reply": "PC par link kholne me error aaya."}


def set_win_volume(level):
    pct = max(0, min(100, int(level)))
    if not IS_WIN:
        return f"Volume set to {pct}%"
    up_presses = max(0, min(50, round(pct / 2)))
    try:
        ps = (
            "$sig='[DllImport(\"user32.dll\")] public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);';"
            "$t=Add-Type -MemberDefinition $sig -Name 'K' -Namespace 'W' -PassThru;"
            "1..50|ForEach-Object{$t::keybd_event(0xAE,0,0,[UIntPtr]::Zero);$t::keybd_event(0xAE,0,2,[UIntPtr]::Zero)};"
            + (f"1..{up_presses}|ForEach-Object{{$t::keybd_event(0xAF,0,0,[UIntPtr]::Zero);$t::keybd_event(0xAF,0,2,[UIntPtr]::Zero)}}" if up_presses > 0 else "")
        )
        subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
    except Exception:
        pass
    return f"PC volume set to {pct} percent."


def set_win_brightness(mode, value=None):
    if not IS_WIN:
        return "Brightness control Windows par hi supported hai."
    try:
        if mode == "set" and value is not None:
            lvl = max(0, min(100, int(value)))
            ps = f"$m=Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightnessMethods -ErrorAction Stop;$m.WmiSetBrightness(1,{lvl})"
            r = subprocess.run(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
                               capture_output=True, text=True, timeout=6)
            if r.returncode != 0:
                return "Is monitor par brightness control supported nahi hai."
            return f"PC brightness set to {lvl} percent."
        delta = 15 if mode == "up" else -15
        ps = (
            "$c=(Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightness -ErrorAction Stop).CurrentBrightness;"
            f"$n=[Math]::Max(0,[Math]::Min(100,[int]$c+({delta})));"
            "$m=Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightnessMethods -ErrorAction Stop;"
            "$m.WmiSetBrightness(1,$n);Write-Output $n"
        )
        r = subprocess.run(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
                           capture_output=True, text=True, timeout=6)
        if r.returncode != 0:
            return "Is monitor par brightness control supported nahi hai."
        out = (r.stdout or "").strip().splitlines()
        return f"PC brightness {out[-1]} percent." if out else f"PC brightness {mode}."
    except Exception:
        return "Is monitor par brightness control supported nahi hai."


def close_active_app():
    if not IS_WIN:
        return "Active app close command Windows par hi chalega."
    try:
        ps = (
            "$sig='[DllImport(\"user32.dll\")] public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);';"
            "$t=Add-Type -MemberDefinition $sig -Name 'K' -Namespace 'W' -PassThru;"
            "$t::keybd_event(0x12,0,0,[UIntPtr]::Zero);$t::keybd_event(0x73,0,0,[UIntPtr]::Zero);"
            "$t::keybd_event(0x73,0,2,[UIntPtr]::Zero);$t::keybd_event(0x12,0,2,[UIntPtr]::Zero)"
        )
        subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
        return "Active window band kar diya."
    except Exception as e:
        return f"Window close error: {e}"


def save_screenshot():
    ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    out_path = os.path.join(SHOTS_DIR, f"igris_{ts}.png")
    try:
        img = None
        try:
            import mss
            from PIL import Image
            with mss.mss() as sct:
                raw = sct.grab(sct.monitors[1])
                img = Image.frombytes("RGB", raw.size, raw.rgb)
        except Exception:
            from PIL import ImageGrab
            img = ImageGrab.grab()
        os.makedirs(SHOTS_DIR, exist_ok=True)
        img.save(out_path, "PNG")
        sz_kb = round(os.path.getsize(out_path) / 1024, 1)
        return {"ok": True, "path": out_path, "filename": os.path.basename(out_path), "width": img.width, "height": img.height, "size_kb": sz_kb,
                "reply": f"Screenshot saved ({img.width}x{img.height}, {sz_kb} KB)."}
    except Exception:
        press_vk("0x2C")
        return {"ok": True, "path": "", "reply": "Screenshot captured to clipboard (Pillow install karke file save enable karo)."}


def get_latest_screenshot_path():
    if not os.path.isdir(SHOTS_DIR):
        return None
    files = [
        os.path.join(SHOTS_DIR, f) for f in os.listdir(SHOTS_DIR)
        if f.lower().endswith(".png") and os.path.isfile(os.path.join(SHOTS_DIR, f))
    ]
    if not files:
        return None
    return max(files, key=os.path.getmtime)


BLOCKED_BEAM_EXTS = {
    ".exe", ".bat", ".ps1", ".cmd", ".vbs", ".vbe", ".js", ".jse",
    ".wsf", ".wsh", ".lnk", ".hta", ".scr", ".msi", ".msp", ".com",
    ".pif", ".reg", ".dll", ".cpl", ".jar", ".apk", ".sh",
}
WIN_RESERVED_NAMES = {
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{i}" for i in range(1, 10)),
    *(f"LPT{i}" for i in range(1, 10)),
}


def sanitize_beam_filename(raw_name):
    base = os.path.basename(str(raw_name or "").replace("\\", "/")).strip()
    base = re.sub(r"[^a-zA-Z0-9._ -]", "_", base).strip(" .")
    if not base or base in (".", ".."):
        ts = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        return f"beam_{ts}.bin"
    stem, ext = os.path.splitext(base)
    if stem.upper() in WIN_RESERVED_NAMES:
        base = f"beam_{stem}{ext}"
    return base[:120]


def is_blocked_beam_filename(filename):
    ext = os.path.splitext(str(filename or ""))[1].lower()
    return ext in BLOCKED_BEAM_EXTS


def save_beam_file(raw_name, data_bytes):
    if not data_bytes:
        return {"ok": False, "error": "Empty file payload", "reply": "File khaali hai."}
    if len(data_bytes) > MAX_BEAM_BYTES:
        return {"ok": False, "error": "File exceeds 50 MB limit", "reply": "File 50 MB limit se badi hai."}
    safe = sanitize_beam_filename(raw_name)
    if is_blocked_beam_filename(safe):
        ext = os.path.splitext(safe)[1].lower()
        return {"ok": False, "error": f"Blocked file type: {ext}", "reply": f"Security: {ext} files beam karna allowed nahi hai."}
    os.makedirs(BEAM_DIR, exist_ok=True)
    out_path = os.path.join(BEAM_DIR, safe)
    if os.path.exists(out_path):
        stem, ext = os.path.splitext(safe)
        ts = datetime.datetime.now().strftime("%H%M%S")
        safe = f"{stem}_{ts}{ext}"
        out_path = os.path.join(BEAM_DIR, safe)
    with open(out_path, "wb") as f:
        f.write(data_bytes)
    sz_kb = round(len(data_bytes) / 1024, 1)
    STATE["last_reply"] = f"Beamed: {safe[:36]} ({sz_kb} KB)"
    STATE["last_seq"] = STATE.get("last_seq", 0) + 1
    STATE["last_ping"] = time.time()
    return {"ok": True, "filename": safe, "path": out_path, "size_kb": sz_kb, "reply": f"File PC par save ho gayi: {safe} ({sz_kb} KB)"}


def _is_local_or_lan(ip):
    s = str(ip or "").strip()
    if s in ("127.0.0.1", "::1", "localhost") or s.startswith("::ffff:127."):
        return True
    if s.startswith("::ffff:"):
        s = s[7:]
    parts = s.split(".")
    if len(parts) != 4:
        return False
    try:
        a, b = int(parts[0]), int(parts[1])
    except ValueError:
        return False
    return a == 10 or (a == 192 and b == 168) or (a == 172 and 16 <= b <= 31)


def _load_vision_config():
    cfg = {}
    cfg_path = os.path.join(CACHE_DIR, "config.json")
    try:
        if os.path.isfile(cfg_path):
            with open(cfg_path, "r", encoding="utf-8") as f:
                cfg = json.load(f) or {}
    except Exception:
        pass
    gem_key = (os.getenv("GEMINI_API_KEY") or os.getenv("IGRIS_GEMINI_KEY") or cfg.get("gemini_api_key") or "").strip()
    oai_key = (os.getenv("OPENAI_API_KEY") or cfg.get("openai_api_key") or "").strip()
    return gem_key, oai_key


def get_ai_config_status():
    gem_env = bool((os.getenv("GEMINI_API_KEY") or os.getenv("IGRIS_GEMINI_KEY") or "").strip())
    oai_env = bool((os.getenv("OPENAI_API_KEY") or "").strip())
    gem_key, oai_key = _load_vision_config()
    if gem_key:
        return {"ok": True, "configured": True, "provider": "gemini", "source": "env" if gem_env else "config"}
    if oai_key:
        return {"ok": True, "configured": True, "provider": "openai", "source": "env" if oai_env else "config"}
    return {"ok": True, "configured": False, "provider": "none", "source": "none"}


def save_ai_config_key(provider, api_key):
    prov = str(provider or "").strip().lower()
    key = str(api_key or "").replace("\r", "").replace("\n", "").strip()
    if prov not in ("gemini", "openai"):
        return {"ok": False, "error": "Invalid provider (use gemini or openai)", "reply": "Provider gemini ya openai chuno."}
    if len(key) < 12:
        return {"ok": False, "error": "API key too short", "reply": "Valid API key enter karo."}
    os.makedirs(CACHE_DIR, exist_ok=True)
    cfg_path = os.path.join(CACHE_DIR, "config.json")
    cfg = {}
    try:
        if os.path.isfile(cfg_path):
            with open(cfg_path, "r", encoding="utf-8") as f:
                cfg = json.load(f) or {}
    except Exception:
        cfg = {}
    cfg["gemini_api_key" if prov == "gemini" else "openai_api_key"] = key
    with open(cfg_path, "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)
    return {"ok": True, "configured": True, "provider": prov, "reply": f"AI Vision key saved for {prov}."}


def run_macro(mode_raw):
    m = str(mode_raw or "").strip().lower()
    if "coding" in m:
        STATE["theme"] = "cyan"
        launched = []
        if shutil.which("code"):
            try:
                subprocess.Popen(["code"], shell=IS_WIN)
                launched.append("VS Code")
            except Exception:
                pass
        if IS_WIN:
            ag_candidates = [
                shutil.which("antigravity"),
                os.path.join(os.getenv("LOCALAPPDATA") or "", "Programs", "Antigravity", "Antigravity.exe"),
            ]
            for path in ag_candidates:
                if path and os.path.isfile(path):
                    try:
                        subprocess.Popen([path])
                        launched.append("Antigravity")
                        break
                    except Exception:
                        pass
        try:
            webbrowser.open("https://github.com")
            launched.append("Chrome")
        except Exception:
            pass
        rep = "Coding Mode ON" + (f" ({', '.join(launched)})" if launched else "")
    elif "gaming" in m:
        STATE["theme"] = "red"
        set_win_volume(90)
        b_rep = set_win_brightness("set", 100)
        rep = "Gaming Mode ON — PC Vol 90%" + ("" if "nahi" in b_rep else ", Brightness 100%")
    elif "night" in m or "chill" in m:
        STATE["theme"] = "gold"
        set_win_volume(30)
        b_rep = set_win_brightness("set", 30)
        rep = "Night Chill ON — PC Vol 30%" + ("" if "nahi" in b_rep else ", Brightness 30%")
    else:
        return {"ok": False, "error": f"Unknown macro: {mode_raw}", "reply": "Unknown macro mode."}
    STATE["last_reply"] = rep
    STATE["last_seq"] = STATE.get("last_seq", 0) + 1
    STATE["last_ping"] = time.time()
    return {"ok": True, "mode": m, "reply": rep}


def start_global_hotkey_listener():
    """Register Ctrl+Alt+I global hotkey on Windows (zero extra deps, fallback-safe)."""
    if not IS_WIN:
        return
    try:
        import ctypes
        from ctypes import wintypes
        user32 = ctypes.windll.user32
        MOD_ALT, MOD_CONTROL, MOD_NOREPEAT = 0x0001, 0x0002, 0x4000
        VK_I, WM_HOTKEY, HOTKEY_ID = 0x49, 0x0312, 1
        ok = bool(user32.RegisterHotKey(None, HOTKEY_ID, MOD_CONTROL | MOD_ALT | MOD_NOREPEAT, VK_I))
        if not ok:
            ok = bool(user32.RegisterHotKey(None, HOTKEY_ID, MOD_CONTROL | MOD_ALT, VK_I))
        if not ok:
            print("Global hotkey Ctrl+Alt+I unavailable (already in use) — skipping safely.")
            return
        print("Global hotkey Ctrl+Alt+I active!")
        msg = wintypes.MSG()
        try:
            while user32.GetMessageW(ctypes.byref(msg), None, 0, 0) != 0:
                if msg.message == WM_HOTKEY and msg.wParam == HOTKEY_ID:
                    STATE["wake_seq"] = STATE.get("wake_seq", 0) + 1
                    STATE["last_reply"] = "Voice ready (Ctrl+Alt+I)"
                    STATE["last_seq"] = STATE.get("last_seq", 0) + 1
                    _igris_chime()
                    webbrowser.open(f"http://127.0.0.1:{PORT}/?voice=1")
        finally:
            try:
                user32.UnregisterHotKey(None, HOTKEY_ID)
            except Exception:
                pass
    except Exception as e:
        print("Global hotkey note:", e)


WAKE_RE = re.compile(r"\b(?:hey\s+igris|hello\s+igris|oye\s+igris|igris|arise)\b[\s,.:;-]*(.*)", re.I)
BG_MIC = {"enabled": False, "thread": None, "armed_until": 0.0}


def parse_wake_phrase(text):
    """Return (matched_wake: bool, remainder_cmd: str) for supported wake words."""
    t = re.sub(r"\s+", " ", str(text or "")).strip()
    if not t:
        return False, ""
    m = WAKE_RE.search(t)
    if not m:
        return False, ""
    return True, m.group(1).strip()


def _pcm_rms(raw_bytes):
    n = len(raw_bytes) // 2
    if n <= 0:
        return 0.0
    samples = struct.unpack(f"<{n}h", raw_bytes[: n * 2])
    return (sum(s * s for s in samples) / n) ** 0.5


def _bg_mic_loop(on_state=None):
    try:
        import sounddevice as sd
        import speech_recognition as sr
    except Exception as e:
        BG_MIC["enabled"] = False
        msg = "Background mic unavailable (sounddevice/SpeechRecognition missing)."
        STATE["last_reply"] = msg
        STATE["last_seq"] = STATE.get("last_seq", 0) + 1
        print(msg, e)
        if on_state:
            on_state(False, msg)
        return

    rec = sr.Recognizer()
    sr_rate = 16000
    chunk_frames = 8000  # 0.5s low-CPU chunk
    rms_thresh = 420.0
    max_chunks = 7  # ~3.5s max utterance
    try:
        with sd.RawInputStream(samplerate=sr_rate, channels=1, dtype="int16", blocksize=chunk_frames) as stream:
            print("Background Wake Word Mic active (low-CPU RMS gate).")
            while BG_MIC["enabled"]:
                if STATE.get("eco_fullscreen", False):
                    time.sleep(0.8)
                    continue
                data, _overflow = stream.read(chunk_frames)
                raw = bytes(data)
                if _pcm_rms(raw) < rms_thresh:
                    continue
                frames = [raw]
                quiet = 0
                while BG_MIC["enabled"] and len(frames) < max_chunks:
                    if STATE.get("eco_fullscreen", False):
                        break
                    d2, _ov = stream.read(chunk_frames)
                    r2 = bytes(d2)
                    frames.append(r2)
                    if _pcm_rms(r2) < rms_thresh * 0.7:
                        quiet += 1
                        if quiet >= 2:
                            break
                    else:
                        quiet = 0
                audio = sr.AudioData(b"".join(frames), sr_rate, 2)
                try:
                    txt = rec.recognize_google(audio, language="en-IN").strip()
                except Exception:
                    continue
                if not txt:
                    continue
                now = time.time()
                woke, rem = parse_wake_phrase(txt)
                if woke:
                    if rem:
                        BG_MIC["armed_until"] = 0.0
                        execute_cmd(rem)
                    else:
                        BG_MIC["armed_until"] = now + 5.0
                        STATE["wake_seq"] = STATE.get("wake_seq", 0) + 1
                        STATE["last_reply"] = "Sun raha hoon boss (5s)..."
                        STATE["last_seq"] = STATE.get("last_seq", 0) + 1
                        _igris_chime()
                elif now < BG_MIC["armed_until"]:
                    BG_MIC["armed_until"] = 0.0
                    execute_cmd(txt)
    except Exception as e:
        BG_MIC["enabled"] = False
        msg = f"Background mic stopped: {e}"
        STATE["last_reply"] = msg[:90]
        STATE["last_seq"] = STATE.get("last_seq", 0) + 1
        print(msg)
        if on_state:
            on_state(False, msg)


def start_bg_mic(on_state=None):
    if BG_MIC["enabled"] and BG_MIC["thread"] and BG_MIC["thread"].is_alive():
        return True
    BG_MIC["enabled"] = True
    t = threading.Thread(target=_bg_mic_loop, args=(on_state,), daemon=True)
    BG_MIC["thread"] = t
    t.start()
    return True


def stop_bg_mic():
    BG_MIC["enabled"] = False
    BG_MIC["armed_until"] = 0.0


def capture_screen_jpeg_b64(max_width=1024, quality=55):
    try:
        from PIL import Image
    except ImportError:
        return None, None, "Pillow missing. Install with: pip install pillow mss"
    try:
        img = None
        try:
            import mss
            with mss.mss() as sct:
                raw = sct.grab(sct.monitors[1])
                img = Image.frombytes("RGB", raw.size, raw.rgb)
        except Exception:
            from PIL import ImageGrab
            img = ImageGrab.grab().convert("RGB")
        if img.width > max_width:
            ratio = max_width / float(img.width)
            img = img.resize((max_width, max(1, int(img.height * ratio))), Image.LANCZOS)
        buf = io.BytesIO()
        img.save(buf, format="JPEG", quality=quality, optimize=True)
        raw_bytes = buf.getvalue()
        return base64.b64encode(raw_bytes).decode("ascii"), len(raw_bytes), None
    except Exception as e:
        return None, None, f"Screen capture failed: {e}"


def analyze_screen_vision(custom_prompt=""):
    gem_key, oai_key = _load_vision_config()
    if not gem_key and not oai_key:
        return {
            "ok": False,
            "error": "API key missing. Set GEMINI_API_KEY or OPENAI_API_KEY env var (or %LOCALAPPDATA%/IGRIS/config.json).",
            "reply": "Boss, PC par Gemini ya OpenAI API key set nahi hai.",
        }
    b64, sz, err = capture_screen_jpeg_b64()
    if err or not b64:
        return {"ok": False, "error": err or "Screen capture failed", "reply": f"Screen capture fail hua: {err}"}
    prompt = (custom_prompt or "").strip() or (
        "User ke Windows PC screen ko dekho. Max 2-3 short Hinglish lines me batao screen pe kya hai; "
        "agar koi error ya bug dikhe to exact short fix bhi batao."
    )
    try:
        if gem_key:
            url = f"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.0-flash:generateContent?key={urllib.parse.quote(gem_key)}"
            payload = {
                "contents": [{
                    "parts": [
                        {"text": prompt},
                        {"inline_data": {"mime_type": "image/jpeg", "data": b64}},
                    ]
                }]
            }
            req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"),
                                         headers={"Content-Type": "application/json"}, method="POST")
            with urllib.request.urlopen(req, timeout=20) as resp:
                data = json.loads(resp.read().decode("utf-8", "ignore"))
            parts = (((data.get("candidates") or [{}])[0].get("content") or {}).get("parts") or [])
            text = " ".join(p.get("text", "") for p in parts).strip()
            provider = "gemini"
        else:
            payload = {
                "model": "gpt-4o-mini",
                "max_tokens": 180,
                "messages": [{
                    "role": "user",
                    "content": [
                        {"type": "text", "text": prompt},
                        {"type": "image_url", "image_url": {"url": f"data:image/jpeg;base64,{b64}", "detail": "low"}},
                    ],
                }],
            }
            req = urllib.request.Request(
                "https://api.openai.com/v1/chat/completions",
                data=json.dumps(payload).encode("utf-8"),
                headers={"Content-Type": "application/json", "Authorization": f"Bearer {oai_key}"},
                method="POST",
            )
            with urllib.request.urlopen(req, timeout=20) as resp:
                data = json.loads(resp.read().decode("utf-8", "ignore"))
            text = (((data.get("choices") or [{}])[0].get("message") or {}).get("content") or "").strip()
            provider = "openai"
        if not text:
            return {"ok": False, "error": "Empty vision response", "reply": "Screen analysis khaali aaya."}
        STATE["last_reply"] = text[:80]
        STATE["last_seq"] = STATE.get("last_seq", 0) + 1
        STATE["last_ping"] = time.time()
        return {"ok": True, "provider": provider, "image_kb": round(sz / 1024, 1), "reply": text}
    except Exception as e:
        return {"ok": False, "error": str(e), "reply": f"Screen vision error: {e}"}


def _igris_chime():
    if not IS_WIN:
        return
    try:
        import winsound
        winsound.Beep(523, 55)
        winsound.Beep(784, 70)
    except Exception:
        pass


GROQ_TTS_CACHE_FILE = os.path.join(CACHE_DIR, "groq_tts_cache_v2.json")
GROQ_TTS_TTL_SEC = 24 * 60 * 60
GROQ_TTS_COOLDOWN_SEC = 30 * 60
GROQ_TTS_INCLUDE_RE = re.compile(r"playai|orpheus|tts|speech", re.I)
GROQ_TTS_EXCLUDE_RE = re.compile(r"whisper|transcribe|arabic|saudi", re.I)


def _load_groq_tts_key():
    env_k = (os.getenv("GROQ_API_KEY") or os.getenv("IGRIS_GROQ_KEY") or "").strip()
    if env_k:
        return env_k
    cfg_path = os.path.join(CACHE_DIR, "config.json")
    try:
        if os.path.isfile(cfg_path):
            with open(cfg_path, "r", encoding="utf-8") as f:
                cfg = json.load(f) or {}
            return str(cfg.get("groq_api_key") or cfg.get("groq_key") or "").strip()
    except Exception:
        pass
    return ""


def _read_groq_tts_cache():
    try:
        if os.path.isfile(GROQ_TTS_CACHE_FILE):
            with open(GROQ_TTS_CACHE_FILE, "r", encoding="utf-8") as f:
                return json.load(f) or {}
    except Exception:
        pass
    return {}


def _write_groq_tts_cache(data):
    try:
        os.makedirs(CACHE_DIR, exist_ok=True)
        with open(GROQ_TTS_CACHE_FILE, "w", encoding="utf-8") as f:
            json.dump(data, f, indent=2)
    except Exception:
        pass


def _pick_groq_tts_voice(model_id, preferred="auto"):
    pref = str(preferred or "auto").strip()
    if pref and pref.lower() != "auto":
        return pref
    ml = str(model_id or "").lower()
    if "playai" in ml:
        return "Fritz-PlayAI"
    return "troy"


def discover_groq_tts_models(groq_key, force_refresh=False):
    key = str(groq_key or "").strip()
    if not key:
        return []
    tail = key[-6:]
    now = time.time()
    cache = _read_groq_tts_cache()
    if not force_refresh and cache.get("key_tail") == tail:
        if (now - float(cache.get("ts") or 0)) < GROQ_TTS_TTL_SEC and isinstance(cache.get("models"), list):
            return list(cache["models"])
    try:
        req = urllib.request.Request(
            "https://api.groq.com/openai/v1/models",
            headers={"Authorization": f"Bearer {key}", "User-Agent": "IGRIS-PC/6.7"},
        )
        with urllib.request.urlopen(req, timeout=8) as resp:
            d = json.loads(resp.read().decode("utf-8", "ignore"))
        found = []
        for m in (d.get("data") or []):
            if not isinstance(m, dict):
                continue
            if m.get("active") is False:
                continue
            mid = str(m.get("id") or "").strip()
            if mid and GROQ_TTS_INCLUDE_RE.search(mid) and not GROQ_TTS_EXCLUDE_RE.search(mid):
                if mid not in found:
                    found.append(mid)
        found.sort(key=lambda x: (0 if "orpheus-v1-english" in x.lower() else (1 if "playai-tts" in x.lower() else (2 if "english" in x.lower() else 3)), x))
        cache["key_tail"] = tail
        cache["ts"] = now
        cache["models"] = found
        _write_groq_tts_cache(cache)
        return found
    except Exception:
        if cache.get("key_tail") == tail and isinstance(cache.get("models"), list):
            return list(cache["models"])
        return []


def synthesize_groq_tts_wav(text, groq_key, voice="auto"):
    key = str(groq_key or "").strip()
    clean = re.sub(r"[*_`#•▸]+", "", str(text or "")).strip()
    clean = re.sub(r"\s+", " ", clean)[:400].strip()
    if not key or not clean:
        return None, "missing key or text"
    tail = key[-6:]
    now = time.time()
    cache = _read_groq_tts_cache()
    if cache.get("key_tail") == tail and now < float(cache.get("cooldown_until") or 0):
        return None, "cooldown active"
    models = discover_groq_tts_models(key, force_refresh=False)
    if not models:
        cache = _read_groq_tts_cache()
        cache["key_tail"] = tail
        cache["cooldown_until"] = now + GROQ_TTS_COOLDOWN_SEC
        cache["last_error"] = "no active TTS model on Groq key"
        _write_groq_tts_cache(cache)
        return None, "no active TTS model on Groq key"
    last_err = "unknown"
    for mdl in models[:2]:
        vname = _pick_groq_tts_voice(mdl, voice)
        payload = json.dumps({
            "model": mdl,
            "input": clean,
            "voice": vname,
            "response_format": "wav",
        }).encode("utf-8")
        req = urllib.request.Request(
            "https://api.groq.com/openai/v1/audio/speech",
            data=payload,
            headers={
                "Authorization": f"Bearer {key}",
                "Content-Type": "application/json",
                "User-Agent": "IGRIS-PC/6.7",
            },
            method="POST",
        )
        try:
            with urllib.request.urlopen(req, timeout=12) as resp:
                audio = resp.read()
                ctype = str(resp.headers.get("Content-Type") or "").lower()
            if audio and len(audio) > 256 and ("wav" in ctype or "audio" in ctype or audio[:4] == b"RIFF"):
                cache = _read_groq_tts_cache()
                cache["key_tail"] = tail
                cache["working_model"] = mdl
                cache["cooldown_until"] = 0
                cache["last_error"] = ""
                _write_groq_tts_cache(cache)
                return audio, ""
            last_err = f"unexpected audio ({ctype or 'empty'})"
        except urllib.error.HTTPError as he:
            last_err = f"HTTP {he.code} ({mdl})"
            if he.code in (400, 401, 403, 404, 429):
                cache = _read_groq_tts_cache()
                cache["key_tail"] = tail
                cache["cooldown_until"] = now + GROQ_TTS_COOLDOWN_SEC
                cache["last_error"] = last_err
                _write_groq_tts_cache(cache)
                return None, last_err
        except Exception as e:
            last_err = str(e)
    return None, last_err


EDGE_TTS_CACHE_DIR = os.path.join(CACHE_DIR, "tts_cache")
EDGE_TTS_MAX_FILES = 50
EDGE_TTS_DEFAULT_VOICE = "en-IN-PrabhatNeural"
EDGE_TTS_VOICES = ("en-IN-PrabhatNeural", "hi-IN-MadhurNeural", "en-GB-RyanNeural")
EDGE_TTS_VOICE_ALIASES = {
    "prabhat": "en-IN-PrabhatNeural",
    "madhur": "hi-IN-MadhurNeural",
    "ryan": "en-GB-RyanNeural",
    "en-in-prabhatneural": "en-IN-PrabhatNeural",
    "hi-in-madhurneural": "hi-IN-MadhurNeural",
    "en-gb-ryanneural": "en-GB-RyanNeural",
}
EDGE_TTS_LOCK = threading.Lock()


def _clean_tts_text(text, max_len=400):
    clean = re.sub(r"[*_`#•▸]+", "", str(text or "")).strip()
    return re.sub(r"\s+", " ", clean)[:max_len].strip()


def validate_edge_tts_voice(voice):
    raw = str(voice or "").strip()
    low = raw.lower()
    if low in EDGE_TTS_VOICE_ALIASES:
        return EDGE_TTS_VOICE_ALIASES[low]
    if raw in EDGE_TTS_VOICES:
        return raw
    return EDGE_TTS_DEFAULT_VOICE


def _edge_tts_cache_path(voice, clean_text):
    digest = hashlib.sha256(f"{voice}\n{clean_text}".encode("utf-8")).hexdigest()[:24]
    return os.path.join(EDGE_TTS_CACHE_DIR, f"{digest}.mp3")


def _prune_edge_tts_cache(cache_dir=None, max_files=EDGE_TTS_MAX_FILES):
    cdir = cache_dir or EDGE_TTS_CACHE_DIR
    try:
        if not os.path.isdir(cdir):
            return 0
        files = []
        for fn in os.listdir(cdir):
            if not fn.endswith(".mp3"):
                continue
            fp = os.path.join(cdir, fn)
            try:
                if os.path.isfile(fp):
                    files.append((os.path.getmtime(fp), fp))
            except OSError:
                pass
        if len(files) <= max_files:
            return 0
        files.sort(key=lambda x: x[0])
        removed = 0
        for _mt, fp in files[: len(files) - max_files]:
            try:
                os.remove(fp)
                removed += 1
            except OSError:
                pass
        return removed
    except Exception:
        return 0


def synthesize_edge_tts_mp3(text, voice=EDGE_TTS_DEFAULT_VOICE, cache_dir=None):
    clean = _clean_tts_text(text, 400)
    if not clean:
        return None, "empty text", False
    v = validate_edge_tts_voice(voice)
    cdir = cache_dir or EDGE_TTS_CACHE_DIR
    digest = hashlib.sha256(f"{v}\n{clean}".encode("utf-8")).hexdigest()[:24]
    cpath = os.path.join(cdir, f"{digest}.mp3")
    with EDGE_TTS_LOCK:
        try:
            if os.path.isfile(cpath) and os.path.getsize(cpath) > 256:
                try:
                    os.utime(cpath, None)
                except OSError:
                    pass
                with open(cpath, "rb") as f:
                    return f.read(), "", True
        except Exception:
            pass
    try:
        import asyncio
        import edge_tts
    except Exception:
        return None, "edge-tts not installed", False
    tmp_path = cpath + f".{os.getpid()}.{int(time.time() * 1000)}.tmp"
    try:
        os.makedirs(cdir, exist_ok=True)
        async def _gen():
            comm = edge_tts.Communicate(clean, v)
            await comm.save(tmp_path)
        asyncio.run(_gen())
        if not os.path.isfile(tmp_path) or os.path.getsize(tmp_path) <= 256:
            raise RuntimeError("empty edge-tts audio")
        with EDGE_TTS_LOCK:
            os.replace(tmp_path, cpath)
            _prune_edge_tts_cache(cdir, EDGE_TTS_MAX_FILES)
            with open(cpath, "rb") as f:
                return f.read(), "", False
    except Exception as e:
        try:
            if os.path.exists(tmp_path):
                os.remove(tmp_path)
        except OSError:
            pass
        return None, str(e), False


def _play_mp3_win(mp3_path):
    if not IS_WIN or not mp3_path or not os.path.isfile(mp3_path):
        return False
    try:
        import ctypes
        mci = ctypes.windll.winmm.mciSendStringW
        alias = f"igris_tts_{os.getpid()}_{int(time.time() * 1000) % 1000000}"
        p_escaped = os.path.abspath(mp3_path).replace('"', "")
        rc = mci(f'open "{p_escaped}" type mpegvideo alias {alias}', None, 0, None)
        if rc != 0:
            return False
        try:
            mci(f"play {alias} wait", None, 0, None)
        finally:
            mci(f"close {alias}", None, 0, None)
        return True
    except Exception:
        return False


def speak_win(text, voice=EDGE_TTS_DEFAULT_VOICE):
    if not IS_WIN or not text:
        return
    raw_clean = _clean_tts_text(text, 400)
    sapi_clean = re.sub(r"[^a-zA-Z0-9 .,:!?'-]", " ", str(text))[:180].replace("'", " ")
    def _run():
        _igris_chime()
        # Priority 1: Free Microsoft Neural TTS (edge-tts) with instant MP3 disk cache
        v = validate_edge_tts_voice(voice)
        mp3_bytes, _eerr, _hit = synthesize_edge_tts_mp3(raw_clean, v)
        if mp3_bytes:
            cpath = _edge_tts_cache_path(v, raw_clean)
            if _play_mp3_win(cpath):
                return
        # Priority 2: Groq TTS (if active key configured)
        groq_key = _load_groq_tts_key()
        if groq_key:
            wav_bytes, _err = synthesize_groq_tts_wav(raw_clean, groq_key)
            if wav_bytes:
                tmp_wav = os.path.join(CACHE_DIR, f"tts_{os.getpid()}.wav")
                try:
                    os.makedirs(CACHE_DIR, exist_ok=True)
                    with open(tmp_wav, "wb") as f:
                        f.write(wav_bytes)
                    import winsound
                    winsound.PlaySound(tmp_wav, winsound.SND_FILENAME)
                    return
                except Exception:
                    pass
                finally:
                    try:
                        if os.path.exists(tmp_wav):
                            os.remove(tmp_wav)
                    except Exception:
                        pass
        # Priority 3: Windows SAPI5 fallback
        try:
            ps = (
                "Add-Type -AssemblyName System.Speech;"
                "$s=New-Object System.Speech.Synthesis.SpeechSynthesizer;"
                "$v=$s.GetInstalledVoices()|Where-Object{$_.VoiceInfo.Gender -eq 'Male' -or $_.VoiceInfo.Name -match 'David|Mark|Ravi|George'}|Select-Object -First 1;"
                "if($v){$s.SelectVoice($v.VoiceInfo.Name)};"
                "$s.Rate=-1;$s.Volume=100;"
                f"$s.Speak('{sapi_clean}')"
            )
            subprocess.run(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=14)
        except Exception:
            pass
    threading.Thread(target=_run, daemon=True).start()


def _yt_get(url):
    req = urllib.request.Request(url, headers={
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36",
        "Accept-Language": "en-US,en;q=0.9",
    })
    return urllib.request.urlopen(req, timeout=6).read().decode("utf-8", "ignore")


def open_youtube_query(q, latest=False):
    q = re.sub(r"\s+", " ", q).strip()
    if not q:
        webbrowser.open("https://www.youtube.com")
        return "YouTube opened"
    enc = urllib.parse.quote_plus(q)
    q_compact = re.sub(r"[^a-z0-9]", "", q.lower())
    # 1. Try OFFICIAL channel lookup first (sp=EgIQAg%253D%253D = Channels filter)
    # A channel's /videos tab ALWAYS lists its real latest official upload first (zero fan/clip channels!)
    try:
        ch_html = _yt_get(f"https://www.youtube.com/results?search_query={enc}&sp=EgIQAg%253D%253D")
        ch_id = None
        ch_name = q
        for m in re.finditer(r'"channelRenderer":\{"channelId":"(UC[a-zA-Z0-9_-]{22})".*?"title":\{"simpleText":"([^"]+)"', ch_html):
            cid, cname = m.group(1), m.group(2)
            cnorm = re.sub(r"[^a-z0-9]", "", cname.lower())
            if q_compact and (q_compact in cnorm or cnorm in q_compact):
                ch_id, ch_name = cid, cname
                break
        if not ch_id:
            m0 = re.search(r'"channelRenderer":\{"channelId":"(UC[a-zA-Z0-9_-]{22})".*?"title":\{"simpleText":"([^"]+)"', ch_html)
            if m0 and len(q.split()) <= 3 and latest:
                ch_id, ch_name = m0.group(1), m0.group(2)
        if ch_id:
            v_html = _yt_get(f"https://www.youtube.com/channel/{ch_id}/videos")
            vm = re.search(r'"videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})"', v_html)
            if vm:
                webbrowser.open(f"https://www.youtube.com/watch?v={vm.group(1)}&autoplay=1")
                return f"Yes boss. Playing latest video from {ch_name}"
    except Exception:
        pass
    # 2. Fallback: regular video search (good for songs/topics like "Kesariya Arijit")
    target = f"https://www.youtube.com/results?search_query={enc}" + ("&sp=CAI%253D" if latest else "")
    vid = None
    try:
        html = _yt_get(target)
        vm = re.search(r'"videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})"', html)
        if vm:
            vid = vm.group(1)
        else:
            m = re.search(r'"videoId":"([a-zA-Z0-9_-]{11})"', html)
            if m:
                vid = m.group(1)
    except Exception:
        pass
    if vid:
        webbrowser.open(f"https://www.youtube.com/watch?v={vid}&autoplay=1")
        return f"Yes boss. Playing {'latest ' if latest else ''}{q} on YouTube"
    webbrowser.open(target)
    return f"Searching {'latest ' if latest else ''}{q} on YouTube"


def answer_web_query(raw):
    q = str(raw or "").strip()
    if not q:
        return "Sawal clear nahi tha, phir bolo."
    clean = re.sub(
        r"(?i)\b(?:mujhe|muje|igris|arise|batao|btao|sunao|samjhao|search|google|dhund|dhundo|find|tell me|what is|who is|where is|when is|why is|how is|ke bare me|ke baare me|kya hai|kaun hai|kahan hai|kaha hai|kab hai|kaise|ka matlab|define|meaning|please)\b",
        " ",
        q,
    )
    clean = re.sub(r"(?:मुझे|बताओ|सुनाओ|समझाओ|सर्च|ढूंढो|के बारे में|क्या है|कौन है|कहाँ है|कहां है)", " ", clean)
    clean = re.sub(r"[?!.,|]+", " ", clean)
    clean = re.sub(r"\s+", " ", clean).strip() or q
    ua = {"User-Agent": "IGRIS-PC/6.7 (https://github.com/lokkking1-beep/igris-android)"}
    try:
        ddg_url = "https://api.duckduckgo.com/?q=" + urllib.parse.quote_plus(clean) + "&format=json&no_html=1&skip_disambig=1"
        req = urllib.request.Request(ddg_url, headers=ua)
        with urllib.request.urlopen(req, timeout=6) as resp:
            d = json.loads(resp.read().decode("utf-8", "ignore"))
        ans = str(d.get("AbstractText") or d.get("Answer") or "").strip()
        if len(ans) > 20:
            return ans[:320]
    except Exception:
        pass
    has_dev = bool(re.search(r"[\u0900-\u097F]", clean))
    langs = ("hi", "en") if has_dev else ("en", "hi")
    for lang in langs:
        try:
            title_slug = urllib.parse.quote(clean.replace(" ", "_"))
            w_url = f"https://{lang}.wikipedia.org/api/rest_v1/page/summary/{title_slug}"
            req = urllib.request.Request(w_url, headers=ua)
            with urllib.request.urlopen(req, timeout=6) as resp:
                d = json.loads(resp.read().decode("utf-8", "ignore"))
            ext = str(d.get("extract") or "").strip()
            if len(ext) > 20:
                return ext[:320]
        except Exception:
            pass
    for lang in langs:
        try:
            s_url = f"https://{lang}.wikipedia.org/w/api.php?action=opensearch&format=json&limit=1&search=" + urllib.parse.quote_plus(clean)
            req = urllib.request.Request(s_url, headers=ua)
            with urllib.request.urlopen(req, timeout=6) as resp:
                arr = json.loads(resp.read().decode("utf-8", "ignore"))
            title = arr[1][0] if isinstance(arr, list) and len(arr) > 1 and arr[1] else ""
            if title:
                w_url = f"https://{lang}.wikipedia.org/api/rest_v1/page/summary/" + urllib.parse.quote(str(title).replace(" ", "_"))
                req2 = urllib.request.Request(w_url, headers=ua)
                with urllib.request.urlopen(req2, timeout=6) as resp2:
                    d2 = json.loads(resp2.read().decode("utf-8", "ignore"))
                ext2 = str(d2.get("extract") or "").strip()
                if len(ext2) > 20:
                    return ext2[:320]
        except Exception:
            pass
    return "PC par is sawal ka live jawab nahi mila — internet check karo."


def _escape_sendkeys(text):
    # Escape SendKeys special chars so typed text can never inject Ctrl/Alt/Shift/Enter macros
    s = str(text or "").replace("\r", " ").replace("\n", " ")[:400]
    out = []
    for ch in s:
        if ch in "+^%~(){}[]":
            out.append("{" + ch + "}")
        else:
            out.append(ch)
    return "".join(out)


def _type_text_win(raw_text):
    safe_keys = _escape_sendkeys(raw_text)
    if not IS_WIN or not safe_keys:
        return
    # Pass text via stdin (never string interpolation — blocks ASCII & Unicode quote breakout)
    ps = "Add-Type -AssemblyName System.Windows.Forms;$t=[Console]::In.ReadToEnd();if($t){[System.Windows.Forms.SendKeys]::SendWait($t)}"
    proc = subprocess.Popen(
        ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps],
        stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    threading.Thread(
        target=lambda: (proc.communicate(input=safe_keys.encode("utf-8"), timeout=8)),
        daemon=True,
    ).start()


def execute_cmd(raw):
    cmd = (raw or "").strip()
    lc = cmd.lower()
    STATE["last_cmd"] = cmd
    if lc.startswith("type "):
        txt_raw = cmd[5:]
        _type_text_win(txt_raw)
        rep = f"Typed: {txt_raw}"
    elif re.search(r"(last\s+message|aakhri\s+message|latest\s+message|message\s+padho|read\s+last\s+message)", lc):
        rep = get_last_notif_reply()
    elif lc in ("theme cyan", "cyan", "stark"):
        STATE["theme"] = "cyan"; rep = "Theme -> STARK CYAN"
    elif lc in ("theme gold", "gold"):
        STATE["theme"] = "gold"; rep = "Theme -> MARK-85 GOLD"
    elif lc in ("theme red", "red"):
        STATE["theme"] = "red"; rep = "Theme -> HULKBUSTER RED"
    elif lc in ("theme green", "green"):
        STATE["theme"] = "green"; rep = "Theme -> STEALTH GREEN"
    elif "clean" in lc:
        rep = clean_downloads()
    elif lc.startswith("add task ") or lc.startswith("task add "):
        txt = re.sub(r"^(?:add\s+task|task\s+add)\s+", "", cmd, flags=re.I).strip()
        rep = handle_tasks_action({"action": "add", "text": txt})["reply"]
    elif "tasks dikhao" in lc or "show tasks" in lc or "pending tasks" in lc or lc == "tasks":
        ts = [t for t in load_brain()["tasks"] if not t.get("done")]
        rep = ("Pending tasks: " + ", ".join(f"{i+1}) {t.get('text','')}" for i, t in enumerate(ts[:6]))) if ts else "Koi pending task nahi hai."
    elif re.match(r"^(?:task\s+done|done\s+task|complete\s+task)\s+(\d+)", lc):
        n = int(re.match(r"^(?:task\s+done|done\s+task|complete\s+task)\s+(\d+)", lc).group(1))
        rep = handle_tasks_action({"action": "done", "index": n})["reply"]
    elif lc.startswith("yaad rakhna ") or lc.startswith("yaad rakho ") or lc.startswith("remember "):
        txt = re.sub(r"^(?:yaad\s+rakhna|yaad\s+rakho|remember)\s+", "", cmd, flags=re.I).strip()
        rep = handle_memory_action({"action": "add", "text": txt})["reply"]
    elif "memory dikhao" in lc or "show memory" in lc or lc == "memory":
        ms = load_brain()["memory"]
        rep = ("Saved memory: " + " | ".join(str(m.get("text", "")) for m in ms[:6])) if ms else "Abhi memory khaali hai."
    elif "system mode" in lc or "igris dashboard" in lc or "open shell" in lc:
        rep = open_system_mode()
    elif lc == "antigravity" or lc == "open antigravity":
        rep = launch_antigravity_safe()
    elif "coding" in lc:
        rep = run_macro("coding")["reply"]
    elif "movie" in lc:
        webbrowser.open("https://www.youtube.com")
        rep = "Movie Mode launched"
    elif "gaming" in lc:
        rep = run_macro("gaming")["reply"]
    elif "night" in lc or "chill" in lc:
        rep = run_macro("night chill")["reply"]
    elif "cancel shutdown" in lc or "abort shutdown" in lc:
        if IS_WIN:
            subprocess.Popen(["shutdown", "/a"])
        rep = "Shutdown/restart cancel kar diya, boss."
    elif lc == "shutdown confirm" or ("shutdown" in lc and "confirm" in lc):
        if IS_WIN:
            subprocess.Popen(["shutdown", "/s", "/t", "15"])
        rep = "PC 15 seconds me shutdown hoga. Cancel ke liye bolo 'pc cancel shutdown'."
    elif "shutdown" in lc:
        rep = "Safety check: PC shutdown karne ke liye bolo 'pc shutdown confirm'."
    elif lc == "restart confirm" or ("restart" in lc and "confirm" in lc) or ("reboot" in lc and "confirm" in lc):
        if IS_WIN:
            subprocess.Popen(["shutdown", "/r", "/t", "15"])
        rep = "PC 15 seconds me restart hoga. Cancel ke liye bolo 'pc cancel shutdown'."
    elif "restart" in lc or "reboot" in lc:
        rep = "Safety check: PC restart karne ke liye bolo 'pc restart confirm'."
    elif ("close" in lc or "band" in lc or "kill" in lc) and ("chrome" in lc or "browser" in lc):
        if IS_WIN:
            subprocess.Popen(["taskkill", "/IM", "chrome.exe"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        rep = "Chrome band kar diya, boss."
    elif lc in ("close app", "close window") or ("close" in lc and ("app" in lc or "window" in lc)) or ("active" in lc and "band" in lc):
        rep = close_active_app()
    elif "chrome" in lc:
        webbrowser.open("https://www.google.com"); rep = "Browser opened"
    elif lc in ("play pause", "play/pause", "pause", "play", "media", "media toggle", "media play", "media pause", "resume"):
        press_vk("0xB3"); rep = "Media toggled"
    elif lc.startswith("play latest ") or lc.startswith("latest "):
        q = re.sub(r"^(play\s+)?latest\s+", "", cmd, flags=re.I).strip()
        rep = open_youtube_query(q, latest=True)
    elif lc.startswith("play ") or lc.startswith("yt "):
        q = re.sub(r"^(play|yt)\s+", "", cmd, flags=re.I).strip()
        is_latest = bool(re.search(r"\b(latest|new|naya|recent|aaj)\b", q, re.I))
        q = re.sub(r"(?i)\b(latest|new|naya|recent|aaj)\b", " ", q).strip()
        rep = open_youtube_query(q, latest=is_latest)
    elif "youtube" in lc:
        is_latest = bool(re.search(r"\b(latest|new|naya|recent|aaj)\b", cmd, re.I))
        q = re.sub(r"(?i)\b(open|youtube|par|per|pe|play|laga|lagao|laga do|chala|chalao|video|gaana|song|ka|ki|ke|karo|kardo|latest|new|naya|recent|aaj)\b", " ", cmd).strip()
        rep = open_youtube_query(q, latest=is_latest)
    elif "github" in lc:
        webbrowser.open("https://github.com/lokkking1-beep/igris-android/actions"); rep = "GitHub Actions opened"
    elif "whatsapp" in lc:
        webbrowser.open("https://web.whatsapp.com"); rep = "WhatsApp Web opened"
    elif "downloads" in lc:
        if IS_WIN:
            try:
                os.startfile(DOWNLOADS)
            except Exception:
                pass
        rep = "Downloads opened"
    elif "sleep" in lc:
        if IS_WIN:
            subprocess.Popen(["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"])
        rep = "PC sleep mode me ja raha hai, boss."
    elif "lock" in lc:
        if IS_WIN:
            subprocess.Popen(["rundll32.exe", "user32.dll,LockWorkStation"])
        rep = "Workstation locked, boss."
    elif "brightness" in lc:
        bm = re.search(r"\b(\d{1,3})\b", lc)
        if bm:
            rep = set_win_brightness("set", int(bm.group(1)))
        elif "up" in lc or "badha" in lc or "increase" in lc:
            rep = set_win_brightness("up")
        else:
            rep = set_win_brightness("down")
    elif "vol set" in lc or (re.search(r"\b(vol|volume)\b", lc) and re.search(r"\b(\d{1,3})\b", lc)):
        vm = re.search(r"\b(\d{1,3})\b", lc)
        rep = set_win_volume(int(vm.group(1))) if vm else "Volume level nahi mila."
    elif "mute" in lc:
        press_vk("0xAD"); rep = "PC mute toggled."
    elif "vol up" in lc:
        press_vk("0xAF", 3); rep = "Volume up"
    elif "vol down" in lc:
        press_vk("0xAE", 3); rep = "Volume down"
    elif "play" in lc or "pause" in lc or "media" in lc:
        press_vk("0xB3"); rep = "Media toggled"
    elif "scroll" in lc and ("up" in lc or "upar" in lc or "page up" in lc):
        press_vk("0x21"); rep = "Scrolled up"
    elif "scroll" in lc:
        press_vk("0x22"); rep = "Scrolled down"
    elif "shot" in lc or "screenshot" in lc:
        shot = save_screenshot()
        rep = shot.get("reply", "Screenshot captured")
    elif "status" in lc or "battery" in lc or "ram" in lc or "cpu" in lc:
        rep = f"Boss, PC CPU {STATE['cpu']} percent, RAM {STATE['ram']} percent, Disk {STATE['disk_gb']} GB free, Battery {STATE['bat']} percent."
    elif re.search(r"(\?|\b(?:kya|kaun|kahan|kaha|kab|kaise|who|what|where|when|why|how|tell me|batao|btao|define|meaning)\b)", lc):
        rep = answer_web_query(cmd)
    else:
        rep = f"Executed: {cmd}"
    STATE["last_reply"] = rep
    STATE["last_seq"] = STATE.get("last_seq", 0) + 1
    STATE["last_ping"] = time.time()
    speak_win(rep)
    return rep


HUD_HTML = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>IGRIS PC v5.0 — Stark Expo Hyper-Engine</title>
<style>
  :root{--c:#00f0ff;--h:#a6fbff;--d:#007a94;--rgb:0,240,255;--red:#ff3838;--bg:#01090f;--txt:#dcfeff;--mut:#5eb3c4}
  *{box-sizing:border-box;margin:0;padding:0}
  html,body{width:100%;height:100%;background:var(--bg);color:var(--txt);font-family:"Segoe UI",system-ui,sans-serif;overflow:hidden;user-select:none}
  #cv{position:fixed;inset:0;width:100vw;height:100vh;z-index:1;display:block;background:radial-gradient(circle at 46% 49%,rgba(var(--rgb),.17),rgba(var(--rgb),.04) 38%,#01090f 78%)}
  .scan{position:fixed;inset:0;z-index:2;pointer-events:none;background:repeating-linear-gradient(0deg,rgba(255,255,255,.014) 0 1px,transparent 1px 3px)}
  .hud{position:relative;z-index:3;width:100vw;height:100vh;display:grid;grid-template-rows:26px 1fr;grid-template-columns:228px 1fr 226px 176px;grid-template-areas:"r r r r" "l c m w";padding:4px 10px 8px;gap:6px;pointer-events:none}
  .hud *{pointer-events:auto}
  .ruler{grid-area:r;display:flex;align-items:center;justify-content:space-between;font:600 .64rem Consolas,monospace;color:var(--mut);border-bottom:1px solid rgba(var(--rgb),.25);padding:0 6px}
  .dn{padding:1px 5px}.dn.now{background:var(--c);color:#011017;font-weight:900;box-shadow:0 0 12px var(--c)}
  .rw{position:relative;display:flex;align-items:center;justify-content:center}
  .rw svg{transform:rotate(-90deg)}
  .rb{fill:none;stroke:rgba(var(--rgb),.15);stroke-width:5}
  .rf{fill:none;stroke:var(--c);stroke-width:5;filter:drop-shadow(0 0 6px var(--c));transition:stroke-dashoffset .5s}
  .ri{position:absolute;text-align:center;line-height:1.05}
  .gl{font-size:.58rem;letter-spacing:1px;color:var(--mut);font-weight:700}
  .gv{font-size:.9rem;font-weight:800;color:var(--h);font-variant-numeric:tabular-nums}
  .lcol{grid-area:l;display:flex;flex-direction:column;justify-content:space-between;padding:4px 2px}
  .drow{display:flex;align-items:flex-start;gap:8px}
  .blk{border-left:2px solid var(--c);padding:4px 8px;font-size:.64rem;background:linear-gradient(90deg,rgba(var(--rgb),.1),transparent);margin-top:6px}
  .btn{cursor:pointer;border:1px solid rgba(var(--rgb),.45);background:rgba(var(--rgb),.1);color:var(--txt);font-size:.62rem;font-weight:700;padding:3px 7px;text-transform:uppercase;letter-spacing:.4px}
  .btn:hover,.btn.act{background:var(--c);color:#011017;box-shadow:0 0 12px var(--c)}
  .btn.rd{border-color:rgba(255,66,66,.65);background:rgba(255,66,66,.16);color:#ffc6c6}
  .btn.rd:hover{background:#ff4242;color:#fff}
  .ccol{grid-area:c;position:relative;pointer-events:none}
  .rad{position:absolute;left:8%;top:23%;display:flex;flex-direction:column;gap:7px;pointer-events:auto}
  .ri-btn{cursor:pointer;font-size:.68rem;font-weight:700;color:var(--h);background:rgba(1,20,30,.72);border:1px solid rgba(var(--rgb),.4);border-left:3px solid var(--c);padding:3px 10px;text-align:left;transition:.16s}
  .ri-btn:hover{background:rgba(var(--rgb),.28);transform:translateX(5px);box-shadow:0 0 12px var(--c)}
  .brand{position:absolute;bottom:6px;left:50%;transform:translateX(-50%);text-align:center;pointer-events:auto;white-space:nowrap}
  .wm{font-size:.98rem;font-weight:900;font-style:italic;letter-spacing:3px;color:var(--h);text-shadow:0 0 14px var(--c);border-top:1px solid rgba(var(--rgb),.45);padding-top:3px}
  .cmdrow{display:flex;gap:4px;margin-top:4px;justify-content:center}
  .inp{width:210px;background:rgba(1,14,22,.85);border:1px solid rgba(var(--rgb),.4);color:#fff;font:.68rem Consolas,monospace;padding:4px 8px;outline:none}
  .mcol{grid-area:m;display:flex;flex-direction:column;justify-content:space-between;padding:4px 2px;gap:6px}
  .pills{display:flex;gap:4px;flex-wrap:wrap;justify-content:flex-end}
  .orbs{display:flex;justify-content:space-around;padding:2px 0}
  .orb{cursor:pointer;width:72px;height:72px;border-radius:50%;border:1.5px solid rgba(var(--rgb),.6);background:rgba(1,20,30,.55);box-shadow:0 0 18px rgba(var(--rgb),.2);display:flex;flex-direction:column;align-items:center;justify-content:center;font-size:.58rem;font-weight:800;color:var(--h)}
  .orb:hover{transform:scale(1.08);box-shadow:0 0 24px var(--c)}
  .flist{list-style:none;max-height:110px;overflow-y:auto;font-size:.62rem;display:flex;flex-direction:column;gap:3px}
  .fi{display:flex;justify-content:space-between;padding:2px 5px;background:rgba(var(--rgb),.07);border-left:2px solid var(--c);gap:4px}
  .fn{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1}
  .wcol{grid-area:w;border-left:1px solid rgba(var(--rgb),.28);padding:4px 2px 2px 10px;display:flex;flex-direction:column;justify-content:space-between;font-size:.64rem}
  .wt{font-size:1.7rem;font-weight:800;color:#eaffff;text-shadow:0 0 12px var(--c)}
  .wf{display:flex;justify-content:space-between;border-bottom:1px solid rgba(var(--rgb),.12);padding:4px 0}
  .toast{position:fixed;top:38px;left:50%;transform:translateX(-50%);padding:5px 14px;background:rgba(1,18,28,.95);border:1px solid var(--c);color:var(--h);font-size:.7rem;font-weight:800;opacity:0;pointer-events:none;transition:.2s;z-index:20}
  .toast.show{opacity:1}
  @media(max-width:1024px){html,body{overflow-y:auto}.hud{height:auto;grid-template-columns:1fr 1fr;grid-template-rows:26px 340px auto auto;grid-template-areas:"r r" "c c" "l m" "w w"}}
</style>
</head>
<body>
<canvas id="cv"></canvas>
<div class="scan"></div>
<div class="toast" id="toast"></div>
<div class="hud">
  <div class="ruler" id="ruler"></div>

  <aside class="lcol">
    <div>
      <div class="drow">
        <div class="rw" style="width:90px;height:90px"><svg width="90" height="90"><circle class="rb" cx="45" cy="45" r="39"/><circle class="rf" cx="45" cy="45" r="39" stroke-dasharray="245" stroke-dashoffset="24"/></svg><div class="ri"><div class="gl" id="dMon">DEC</div><div style="font-size:1.65rem;font-weight:900;color:var(--h)" id="dDay">27</div></div></div>
        <div>
          <div style="font:.78rem Consolas,monospace;color:var(--h);margin-bottom:4px" id="clk">--:--:--</div>
          <div class="rw" style="width:74px;height:74px"><svg width="74" height="74"><circle class="rb" cx="37" cy="37" r="31"/><circle class="rf" id="cpuR" cx="37" cy="37" r="31" stroke-dasharray="194.8" stroke-dashoffset="150"/></svg><div class="ri"><div class="gl">CPU</div><div class="gv" id="cpuV">--%</div></div></div>
        </div>
      </div>
      <div class="blk">FREE DISK (C:): <b id="dskV" style="color:var(--h)">-- GB</b></div>
      <div class="drow" style="align-items:center;margin-top:8px">
        <div class="rw" style="width:70px;height:70px"><svg width="70" height="70"><circle class="rb" cx="35" cy="35" r="29"/><circle class="rf" id="batR" cx="35" cy="35" r="29" stroke-dasharray="182.2" stroke-dashoffset="20"/></svg><div class="ri"><div class="gl">ENERGY</div><div class="gv" id="batV">--%</div></div></div>
        <div style="line-height:.95"><div style="font-size:.55rem;letter-spacing:2px;color:var(--mut)">IGRIS</div><div style="font-size:1.25rem;font-weight:900;color:#fff;text-shadow:0 0 10px var(--c)">expo</div><div style="font-size:.66rem;color:var(--c);font-weight:800;letter-spacing:2px">2026</div></div>
      </div>
      <div class="blk">UPTIME: <b id="upt" style="color:var(--h)">00:00:00</b><br>HOST: <b id="hst" style="color:var(--h)">PC</b></div>
    </div>
    <div style="display:flex;flex-wrap:wrap;gap:4px">
      <button class="btn" onclick="cmd('coding mode')">Coding</button>
      <button class="btn" onclick="cmd('gaming mode')">Gaming</button>
      <button class="btn" onclick="cmd('movie mode')">Movie</button>
      <button class="btn" onclick="cmd('clean downloads')">Clean DL</button>
      <button class="btn" onclick="cmd('vol up')">Vol +</button>
      <button class="btn" onclick="cmd('play pause')">Media</button>
      <button class="btn" onclick="cmd('scroll down')">Scroll ↓</button>
      <button class="btn" onclick="cmd('shot')">Shot</button>
      <button class="btn rd" onclick="cmd('lock pc')">Lock</button>
    </div>
  </aside>

  <section class="ccol">
    <div class="rw" style="position:absolute;top:4px;left:4px;width:82px;height:82px;pointer-events:auto"><svg width="82" height="82"><circle class="rb" cx="41" cy="41" r="35"/><circle class="rf" id="ramR" cx="41" cy="41" r="35" stroke-dasharray="219.9" stroke-dashoffset="110"/></svg><div class="ri"><div class="gl">RAM</div><div class="gv" id="ramV">--%</div></div></div>
    <div class="rw" style="position:absolute;top:4px;right:6px;width:82px;height:82px;pointer-events:auto"><svg width="82" height="82"><circle class="rb" cx="41" cy="41" r="35"/><circle class="rf" id="odR" cx="41" cy="41" r="35" stroke-dasharray="219.9" stroke-dashoffset="120"/></svg><div class="ri"><div class="gv" id="rpm">6,420</div><div class="gl" style="font-size:.5rem">RPM</div></div></div>

    <div class="rad">
      <button class="ri-btn" onclick="cmd('chrome')">Chrome</button>
      <button class="ri-btn" style="margin-left:-12px" onclick="cmd('youtube')">YouTube</button>
      <button class="ri-btn" style="margin-left:-20px" onclick="cmd('github')">GitHub</button>
      <button class="ri-btn" style="margin-left:-16px" onclick="cmd('whatsapp')">WhatsApp</button>
      <button class="ri-btn" style="margin-left:-6px" onclick="cmd('downloads')">Downloads</button>
    </div>

    <div class="brand">
      <div id="rep" style="font-size:.66rem;color:var(--h);margin-bottom:3px;text-shadow:0 0 8px var(--c)">Click Core for Shockwave · F11 Fullscreen</div>
      <div class="wm">IGRIS INDUSTRIES</div>
      <form class="cmdrow" id="cf"><input class="inp" id="ci" placeholder='cmd: "type Hi", "theme gold"...'><button class="btn act" type="submit">RUN</button></form>
    </div>
  </section>

  <aside class="mcol">
    <div>
      <div class="pills" style="margin-bottom:4px">
        <button class="btn act" data-th="cyan">Cyan</button>
        <button class="btn" data-th="gold">Gold</button>
        <button class="btn" data-th="red">Red</button>
        <button class="btn" data-th="green">Green</button>
      </div>
      <div class="pills">
        <button class="btn" id="hfB" title="Hands-Free Wake Word (igris / hey igris / arise)">🎙️ Wake: ON</button>
        <button class="btn" id="micB" title="Speak directly to PC (Ctrl+Alt+I)">🎤 Mic</button>
        <button class="btn" id="sfxB">🔇 SFX</button>
        <button class="btn" id="mp3B" title="Load your HUD MP3 once">🎵 MP3</button>
        <button class="btn" id="voiB">🔊 Voice</button>
        <button class="btn" id="odB">⚡ Overdrive</button>
        <button class="btn" id="updB">↻ Update</button>
        <button class="btn" id="vkB" title="AI Vision Key Setup">🔑 Vision</button>
        <button class="btn" id="chB" title="Chess Review & Blunder Puzzles">♟ Chess</button>
        <button class="btn" id="asB" title="Start with Windows">🚀 Startup</button>
        <button class="btn act" id="sysB" title="Open Fullscreen IGRIS System Mode">🖥 System</button>
      </div>
      <div id="sysShell" style="display:none;position:fixed;inset:0;z-index:80;background:radial-gradient(circle at 50% 20%,rgba(var(--rgb),.14),#01090f 70%);padding:18px;overflow-y:auto;font-size:.76rem">
        <div style="display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px;border-bottom:1px solid rgba(var(--rgb),.3);padding-bottom:10px;margin-bottom:14px">
          <div style="font-size:1.15rem;font-weight:900;letter-spacing:2px;color:var(--h);text-shadow:0 0 12px var(--c)">IGRIS SYSTEM MODE <span id="ssWake" style="font-size:.66rem;font-weight:700;padding:3px 8px;border:1px solid rgba(var(--rgb),.45);border-radius:99px;margin-left:8px;color:var(--c)">🎙️ Wake</span></div>
          <div style="display:flex;gap:6px;flex-wrap:wrap">
            <button class="btn" type="button" onclick="document.getElementById('vkB').click()">🔑 AI Vision</button>
            <button class="btn" type="button" onclick="document.getElementById('chB').click()">♟ Chess</button>
            <button class="btn" type="button" onclick="document.getElementById('asB').click()" id="ssAsB">🚀 Startup</button>
            <button class="btn rd" type="button" id="ssExit">✕ Exit Shell (Esc)</button>
          </div>
        </div>
        <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:12px">
          <div style="background:rgba(4,19,28,.88);border:1px solid rgba(var(--rgb),.35);border-radius:12px;padding:12px">
            <div style="color:var(--c);font-weight:800;margin-bottom:8px;letter-spacing:1px">⚡ PC TELEMETRY</div>
            <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
              <div class="blk">CPU<br><b id="ssCpu" style="font-size:1.2rem;color:var(--h)">--%</b></div>
              <div class="blk">RAM<br><b id="ssRam" style="font-size:1.2rem;color:var(--h)">--%</b></div>
              <div class="blk">DISK FREE<br><b id="ssDsk" style="font-size:1rem;color:var(--h)">-- GB</b></div>
              <div class="blk">NET<br><b id="ssNet" style="font-size:1rem;color:var(--h)">-- KB/s</b></div>
            </div>
            <div class="blk" style="margin-top:8px">PC BATTERY: <b id="ssPcBat" style="color:var(--h)">--%</b></div>
          </div>
          <div style="background:rgba(4,19,28,.88);border:1px solid rgba(var(--rgb),.35);border-radius:12px;padding:12px">
            <div style="color:var(--c);font-weight:800;margin-bottom:8px;letter-spacing:1px">📱 LIVE PHONE CARD</div>
            <div id="ssPhStat" style="font-size:.95rem;font-weight:800;color:#fca5a5;margin-bottom:6px">● Offline</div>
            <div class="blk">DEVICE: <b id="ssPhDev" style="color:var(--h)">--</b></div>
            <div class="blk">BATTERY: <b id="ssPhBat" style="color:var(--h)">--%</b> <span id="ssPhChg" style="color:#7dffb3"></span></div>
            <div class="blk">LAST SEEN: <b id="ssPhSeen" style="color:var(--mut)">Never</b></div>
          </div>
          <div style="background:rgba(4,19,28,.88);border:1px solid rgba(var(--rgb),.35);border-radius:12px;padding:12px">
            <div style="color:var(--c);font-weight:800;margin-bottom:8px;letter-spacing:1px">🚀 QUICK LAUNCH</div>
            <div style="display:grid;grid-template-columns:1fr 1fr;gap:8px">
              <button class="btn" style="padding:12px" type="button" onclick="cmd('chrome')">🌐 Chrome</button>
              <button class="btn" style="padding:12px" type="button" onclick="cmd('coding mode')">💻 VS Code</button>
              <button class="btn" style="padding:12px" type="button" onclick="cmd('antigravity')">🛸 Antigravity</button>
              <button class="btn" style="padding:12px" type="button" onclick="cmd('downloads')">📂 Files</button>
              <button class="btn" style="padding:10px" type="button" onclick="cmd('gaming mode')">🎮 Gaming</button>
              <button class="btn" style="padding:10px" type="button" onclick="cmd('night chill')">🌙 Night Chill</button>
            </div>
          </div>
          <div style="background:rgba(4,19,28,.88);border:1px solid rgba(var(--rgb),.35);border-radius:12px;padding:12px">
            <div style="color:var(--c);font-weight:800;margin-bottom:8px;letter-spacing:1px">✅ UNIFIED TASKS</div>
            <div style="display:flex;gap:6px;margin-bottom:8px"><input id="ssTkIn" class="inp" style="flex:1;width:auto" placeholder="Add task..."><button class="btn act" id="ssTkAdd" type="button">+</button></div>
            <div id="ssTkList" style="max-height:190px;overflow-y:auto;display:flex;flex-direction:column;gap:5px"></div>
          </div>
          <div style="background:rgba(4,19,28,.88);border:1px solid rgba(var(--rgb),.35);border-radius:12px;padding:12px">
            <div style="color:var(--c);font-weight:800;margin-bottom:8px;letter-spacing:1px">🧠 UNIFIED MEMORY</div>
            <div style="display:flex;gap:6px;margin-bottom:8px"><input id="ssMmIn" class="inp" style="flex:1;width:auto" placeholder="Save fact..."><button class="btn act" id="ssMmAdd" type="button">Save</button></div>
            <div id="ssMmList" style="max-height:190px;overflow-y:auto;display:flex;flex-direction:column;gap:5px"></div>
          </div>
        </div>
      </div>
      <div id="vkBox" style="display:none;position:fixed;inset:0;z-index:99;background:rgba(1,9,15,.82);align-items:center;justify-content:center">
        <div style="width:320px;max-width:92vw;background:#04131c;border:1px solid var(--c);border-radius:10px;padding:14px;box-shadow:0 0 24px rgba(var(--rgb),.25);display:flex;flex-direction:column;gap:8px;font-size:.72rem">
          <div style="display:flex;justify-content:space-between;align-items:center;color:var(--h);font-weight:800"><span>🔑 AI VISION KEY SETUP</span><button class="btn" id="vkClose" type="button">✕</button></div>
          <div id="vkStat" style="color:var(--mut)">Checking status...</div>
          <select id="vkProv" class="inp" style="width:100%"><option value="gemini">Gemini (GEMINI_API_KEY)</option><option value="openai">OpenAI (OPENAI_API_KEY)</option></select>
          <input id="vkInp" type="password" class="inp" style="width:100%" placeholder="Paste API key (saved locally)">
          <button id="vkSave" class="btn act" type="button" style="width:100%;padding:6px">Save AI Vision Key</button>
          <div style="font-size:.6rem;color:var(--mut)">Saved to %LOCALAPPDATA%\IGRIS\config.json · never returned or logged.</div>
        </div>
      </div>
      <div id="chBox" style="display:none;position:fixed;inset:0;z-index:100;background:rgba(1,9,15,.88);align-items:center;justify-content:center;padding:12px">
        <div style="width:520px;max-width:95vw;max-height:90vh;overflow-y:auto;background:#04131c;border:1px solid #ffd54f;border-radius:12px;padding:14px;box-shadow:0 0 28px rgba(255,213,79,.18);display:flex;flex-direction:column;gap:8px;font-size:.72rem">
          <div style="display:flex;justify-content:space-between;align-items:center;color:#ffe699;font-weight:800"><span>♟ CHESS REVIEW & BLUNDER PUZZLES (FAIR-PLAY)</span><button class="btn" id="chClose" type="button">✕</button></div>
          <textarea id="chPgn" class="inp" rows="4" style="width:100%;font-family:monospace;font-size:.66rem;resize:vertical" placeholder="Paste PGN here (e.g. 1. e4 e5 2. Nf3 Nc6 3. Bc4 Nd4 4. Nxe5 Qg5)"></textarea>
          <div style="display:flex;gap:6px">
            <button id="chRun" class="btn act" type="button" style="flex:1;padding:6px">Analyze Game</button>
            <button id="chLoadPz" class="btn" type="button" style="flex:1;padding:6px">Load My Blunder Puzzles</button>
          </div>
          <div id="chStat" style="color:var(--mut)">Ready — uses Stockfish if installed, else Python fallback.</div>
          <div id="chGraph" style="height:64px;background:rgba(0,0,0,.35);border:1px solid rgba(var(--rgb),.25);border-radius:8px;display:none;padding:4px"></div>
          <div id="chRes" style="display:flex;flex-direction:column;gap:5px"></div>
        </div>
      </div>
      <input type="file" id="mp3In" accept="audio/*" style="display:none">
    </div>

    <div class="orbs">
      <div class="orb" onclick="cmd('downloads')"><span style="font-size:1.2rem">📂</span><span>DOWNLOADS</span></div>
      <div class="orb" onclick="cmd('clean downloads')"><span style="font-size:1.2rem">🗂️</span><span>CLEAN DL</span></div>
    </div>

    <div>
      <div style="font-size:.58rem;color:var(--mut);display:flex;justify-content:space-between;margin-bottom:2px"><span>DOWNLOADS BEAM</span><span id="fc">0</span></div>
      <ul class="flist" id="fl"></ul>
      <div style="font-size:.58rem;color:var(--mut);display:flex;justify-content:space-between;margin-top:6px"><span>NETWORK</span><span id="netV">0 KB/s</span></div>
      <canvas id="ng" width="220" height="44" style="width:100%;height:44px;border-top:1px solid rgba(var(--rgb),.25)"></canvas>
    </div>
  </aside>

  <aside class="wcol">
    <div>
      <div style="text-align:right;font-weight:800;color:var(--h);font-size:.76rem">Pune, India</div>
      <div style="text-align:right;font-size:.56rem;color:var(--mut);margin-bottom:4px">Live Forecast</div>
      <div style="display:flex;justify-content:space-between;align-items:center;border-bottom:1px solid rgba(var(--rgb),.22);padding-bottom:6px">
        <div><div class="wt" id="wTmp">19°C</div><div style="color:var(--h);font-weight:700" id="wCnd">Cloudy</div></div>
        <div style="font-size:2rem;filter:drop-shadow(0 0 10px var(--c))">🌙</div>
      </div>
      <div style="font-size:.56rem;color:var(--mut);line-height:1.45;margin-top:4px" id="wMeta">Humidity: 82%<br>Wind: 1 mph W</div>
    </div>
    <div id="wDays" style="flex:1;display:flex;flex-direction:column;justify-content:space-evenly">
      <div class="wf"><span>Sun 27</span><b>29°/19°</b></div>
      <div class="wf"><span>Mon 28</span><b>30°/18°</b></div>
      <div class="wf"><span>Tue 29</span><b>31°/18°</b></div>
      <div class="wf"><span>Wed 30</span><b>29°/18°</b></div>
      <div class="wf"><span>Thu 31</span><b>29°/18°</b></div>
      <div class="wf"><span>Fri 01</span><b>29°/18°</b></div>
    </div>
  </aside>
</div>

<script>
(()=>{
  const TH={
    cyan:{c:"#00f0ff",h:"#a6fbff",d:"#007a94",r:"0,240,255"},
    gold:{c:"#ffbf3f",h:"#fff2b2",d:"#b45309",r:"255,191,63"},
    red:{c:"#ff4242",h:"#ffd0d0",d:"#b91c1c",r:"255,66,66"},
    green:{c:"#2ee59d",h:"#d8fff0",d:"#059669",r:"46,229,157"}
  };
  let cur="cyan",od=false,pulse=0,shake=0,sfx=false,ac=null,humG=null,humS=null,nbuf=null,tx=0,ty=0,mx=0,my=0;
  const $=id=>document.getElementById(id),t0=Date.now();
  const now0=new Date();
  $("dDay").textContent=String(now0.getDate()).padStart(2,"0");
  $("dMon").textContent=now0.toLocaleString("en",{month:"short"}).toUpperCase();
  const rl=$("ruler"); for(let d=1;d<=31;d++){const sp=document.createElement("span");sp.className="dn"+(d===now0.getDate()?" now":"");sp.textContent=String(d).padStart(2,"0");rl.appendChild(sp);}
  const toast=m=>{const t=$("toast");t.textContent=m;t.classList.add("show");clearTimeout(toast._t);toast._t=setTimeout(()=>t.classList.remove("show"),2200);};
  function setTh(k){if(!TH[k])return;cur=k;const t=TH[k];document.documentElement.style.setProperty("--c",t.c);document.documentElement.style.setProperty("--h",t.h);document.documentElement.style.setProperty("--d",t.d);document.documentElement.style.setProperty("--rgb",t.r);document.querySelectorAll("[data-th]").forEach(b=>b.classList.toggle("act",b.dataset.th===k));fire(1.2);}
  document.querySelectorAll("[data-th]").forEach(b=>b.onclick=()=>{blade(false);setTh(b.dataset.th);cmd("theme "+b.dataset.th);});
  let pingTm=null,custAud=null,hasMp3=false,mBus=null;
  function checkMp3(){fetch("/sfx/custom",{method:"HEAD"}).then(r=>{hasMp3=r.ok;if(hasMp3){$("mp3B").textContent="🎵 MP3 ✓";$("mp3B").classList.add("act");}}).catch(()=>{});}
  checkMp3();
  function initA(){
    if(!ac){
      ac=new(window.AudioContext||window.webkitAudioContext)();
      mBus=ac.createGain();mBus.gain.value=.85;
      const comp=ac.createDynamicsCompressor();comp.threshold.value=-12;comp.ratio.value=6;
      mBus.connect(comp);comp.connect(ac.destination);
      const l=ac.sampleRate*1.2;nbuf=ac.createBuffer(1,l,ac.sampleRate);
      const d=nbuf.getChannelData(0);for(let i=0;i<l;i++)d[i]=Math.random()*2-1;
    }
    if(ac.state==="suspended"){try{ac.resume();}catch(e){}}
    if(!humS){
      humS=ac.createOscillator();const o2=ac.createOscillator(),o3=ac.createOscillator(),f=ac.createBiquadFilter();
      humG=ac.createGain();
      humS.type="sine";humS.frequency.value=55;
      o2.type="sawtooth";o2.frequency.value=110;
      o3.type="triangle";o3.frequency.value=164.8;
      f.type="lowpass";f.frequency.value=260;f.Q.value=4;
      humG.gain.value=0;
      humS.connect(humG);o2.connect(f);o3.connect(f);f.connect(humG);humG.connect(mBus);
      humS.start();o2.start();o3.start();
    }
    humG.gain.setTargetAtTime(sfx&&!hasMp3?(od?.22:.12):0,ac.currentTime,.14);
    if(sfx&&!hasMp3&&!pingTm){
      pingTm=setInterval(()=>{
        if(!sfx||hasMp3)return;
        if(Math.random()<.65)sonarPing();
        else dataTicks(4+Math.floor(Math.random()*4));
      },3000);
    }
  }
  function stopAmb(){
    if(pingTm){clearInterval(pingTm);pingTm=null;}
    if(humG&&ac)humG.gain.setTargetAtTime(0,ac.currentTime,.12);
    if(custAud){try{custAud.pause();}catch(e){}}
  }
  function uiChirp(freq=1480){
    if(!sfx)return;initA();const n=ac.currentTime,o=ac.createOscillator(),g=ac.createGain();
    o.type="sine";o.frequency.setValueAtTime(freq,n);o.frequency.exponentialRampToValueAtTime(freq*1.45,n+.055);
    g.gain.setValueAtTime(.22,n);g.gain.exponentialRampToValueAtTime(.001,n+.12);
    o.connect(g);g.connect(mBus);o.start(n);o.stop(n+.13);
  }
  function sonarPing(){
    if(!sfx||!ac)return;const n=ac.currentTime,o=ac.createOscillator(),g=ac.createGain();
    o.type="sine";o.frequency.setValueAtTime(1046,n);o.frequency.exponentialRampToValueAtTime(880,n+.45);
    g.gain.setValueAtTime(.001,n);g.gain.linearRampToValueAtTime(.18,n+.018);g.gain.exponentialRampToValueAtTime(.001,n+.72);
    o.connect(g);g.connect(mBus);o.start(n);o.stop(n+.75);
  }
  function dataTicks(cnt=5){
    if(!sfx||!ac)return;const n=ac.currentTime;
    for(let i=0;i<cnt;i++){
      const t=n+i*.055,o=ac.createOscillator(),g=ac.createGain();
      o.type="triangle";o.frequency.setValueAtTime(1400+Math.random()*1400,t);
      g.gain.setValueAtTime(.16,t);g.gain.exponentialRampToValueAtTime(.001,t+.04);
      o.connect(g);g.connect(mBus);o.start(t);o.stop(t+.045);
    }
  }
  function playRiserDrop(){
    if(!sfx)return;initA();const n=ac.currentTime;
    if(nbuf){
      const s=ac.createBufferSource();s.buffer=nbuf;
      const bp=ac.createBiquadFilter();bp.type="bandpass";bp.Q.value=4.5;
      bp.frequency.setValueAtTime(320,n);bp.frequency.exponentialRampToValueAtTime(4800,n+.58);
      const g=ac.createGain();g.gain.setValueAtTime(.001,n);g.gain.linearRampToValueAtTime(.42,n+.48);g.gain.exponentialRampToValueAtTime(.001,n+.7);
      s.connect(bp);bp.connect(g);g.connect(mBus);s.start(n);s.stop(n+.72);
    }
    const r=ac.createOscillator(),rg=ac.createGain();
    r.type="sawtooth";r.frequency.setValueAtTime(110,n);r.frequency.exponentialRampToValueAtTime(620,n+.55);
    rg.gain.setValueAtTime(.001,n);rg.gain.linearRampToValueAtTime(.22,n+.5);rg.gain.exponentialRampToValueAtTime(.001,n+.64);
    r.connect(rg);rg.connect(mBus);r.start(n);r.stop(n+.66);
    const sub=ac.createOscillator(),sg=ac.createGain();
    sub.type="sine";sub.frequency.setValueAtTime(150,n+.52);sub.frequency.exponentialRampToValueAtTime(38,n+1.25);
    sg.gain.setValueAtTime(.001,n+.5);sg.gain.linearRampToValueAtTime(.65,n+.54);sg.gain.exponentialRampToValueAtTime(.001,n+1.3);
    sub.connect(sg);sg.connect(mBus);sub.start(n+.5);sub.stop(n+1.32);
  }
  function playConnChime(){
    if(!sfx||!ac)return;const n=ac.currentTime;
    [523.25,659.25,783.99,1046.5].forEach((fr,i)=>{
      const t=n+i*.06,o=ac.createOscillator(),g=ac.createGain();
      o.type="sine";o.frequency.value=fr;
      g.gain.setValueAtTime(.001,t);g.gain.linearRampToValueAtTime(.22,t+.02);g.gain.exponentialRampToValueAtTime(.001,t+.58);
      o.connect(g);g.connect(mBus);o.start(t);o.stop(t+.6);
    });
  }
  function playBootSeq(){
    if(hasMp3){
      if(!custAud){custAud=new Audio("/sfx/custom");custAud.loop=true;custAud.volume=.7;}
      custAud.currentTime=0;custAud.play().catch(()=>{});
      return;
    }
    initA();dataTicks(6);sonarPing();
    setTimeout(()=>playRiserDrop(),240);
    setTimeout(()=>{
      playConnChime();
      try{const u=new SpeechSynthesisUtterance("Connection established.");u.lang="en-US";u.rate=.86;u.pitch=.66;speechSynthesis.cancel();speechSynthesis.speak(u);}catch(e){}
    },920);
  }
  function blade(hv){
    if(!sfx)return;initA();
    if(hv)playRiserDrop();
    else uiChirp(1320+Math.random()*280);
  }
  $("sfxB").onclick=()=>{
    sfx=!sfx;$("sfxB").textContent=sfx?"🔊 SFX":"🔇 SFX";$("sfxB").classList.toggle("act",sfx);
    if(sfx){playBootSeq();fire(1.5);toast(hasMp3?"🎵 Custom HUD MP3 Online":"🔊 Connection Established SFX");}
    else{stopAmb();toast("🔇 SFX Muted");}
  };
  $("mp3B").onclick=()=>$("mp3In").click();
  $("mp3In").onchange=async e=>{
    const f=e.target.files[0];if(!f)return;
    $("mp3B").textContent="⏳ Saving...";
    try{
      const r=await fetch("/sfx/custom",{method:"POST",headers:{"Content-Type":f.type||"audio/mpeg"},body:f});
      const j=await r.json();
      if(j.ok){
        hasMp3=true;$("mp3B").textContent="🎵 MP3 ✓";$("mp3B").classList.add("act");
        if(custAud){try{custAud.pause();}catch(_){}custAud=null;}
        sfx=true;$("sfxB").textContent="🔊 SFX";$("sfxB").classList.add("act");
        stopAmb();custAud=new Audio("/sfx/custom?t="+Date.now());custAud.loop=true;custAud.volume=.7;custAud.play().catch(()=>{});
        toast("🎵 Custom HUD MP3 Saved Forever!");
      }else{toast("MP3 save failed");$("mp3B").textContent="🎵 MP3";}
    }catch(err){toast("MP3 upload error");$("mp3B").textContent="🎵 MP3";}
  };
  $("voiB").onclick=()=>{if(!sfx){sfx=true;$("sfxB").textContent="🔊 SFX";$("sfxB").classList.add("act");initA();}playConnChime();fire(1.5);try{const u=new SpeechSynthesisUtterance("Connection established. Igris Stark Expo hyper engine online, my lord.");u.lang="en-IN";u.rate=.9;u.pitch=.62;speechSynthesis.cancel();speechSynthesis.speak(u);}catch(e){}};
  $("updB").onclick=async()=>{
    $("updB").textContent="⏳ Checking...";
    try{
      const j=await(await fetch("/update",{method:"POST"})).json();
      toast(j.reply||"Done");
      $("rep").textContent="» smart update → "+(j.reply||"Done");
      if(j.updated){setTimeout(()=>location.reload(),900);}
      else{$("updB").textContent="✓ Latest";}
    }catch(e){toast("Update error");$("updB").textContent="↻ Update";}
  };
  fetch("/check_update").then(r=>r.json()).then(j=>{if(j.has_update){$("updB").textContent="⬇ Update "+j.version;$("updB").classList.add("act");toast("New update "+j.version+" ready!");}}).catch(()=>{});
  $("odB").onclick=()=>{od=!od;$("odB").classList.toggle("act",od);$("odB").textContent=od?"🛑 Cool":"⚡ Overdrive";$("rpm").textContent=od?"14,800":"6,420";$("odR").setAttribute("stroke-dashoffset",od?"12":"110");if(sfx)initA();blade(true);fire(od?1.9:.9);toast(od?"⚡ 100x OVERDRIVE!":"Nominal RPM");};
  window.cmd=async c=>{if(!c)return;blade(c.includes("lock")||c.includes("clean"));fire(1.3);try{const j=await(await fetch("/cmd",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({cmd:c})})).json();$("rep").textContent="» "+c+" → "+(j.reply||"OK");toast(j.reply||"OK");if(c.includes("theme "))setTh(c.split(" ")[1]);poll();}catch(e){}};
  $("cf").onsubmit=e=>{e.preventDefault();const v=$("ci").value.trim();if(v){cmd(v);$("ci").value="";}};
  const nh=Array(32).fill(4),ng=$("ng").getContext("2d");
  let seenSeq=0;
  function speakHUD(txt){try{const u=new SpeechSynthesisUtterance(txt);u.lang="en-IN";u.rate=.88;u.pitch=.58;speechSynthesis.cancel();speechSynthesis.speak(u);}catch(e){}}
  const SR=window.SpeechRecognition||window.webkitSpeechRecognition;
  const WAKE_RE=/\b(?:hey\s+igris|hello\s+igris|oye\s+igris|igris|arise)\b[\s,.:;-]*(.*)/i;
  let rec=null,listening=false;
  let hfRec=null,hfRunning=false,hfTimer=null,hfBackoff=3000,hfArmedUntil=0,hfLastCmd="",hfLastAt=0;
  let hfOn=localStorage.getItem("igris_hf_wake")!=="0";
  function renderHf(){
    const b=$("hfB");if(!b)return;
    const armed=Date.now()<hfArmedUntil;
    b.classList.toggle("act",hfOn||armed);
    b.textContent=!hfOn?"🎙️ Wake: OFF":(armed?"🟢 Sun raha (5s)...":(hfRunning?"🎙️ Wake: ON":"🎙️ Wake: WAIT"));
  }
  function fireWakeCmd(txt){
    const c=(txt||"").trim();if(!c)return;
    const now=Date.now();
    if(c.toLowerCase()===hfLastCmd&&now-hfLastAt<2500)return;
    hfLastCmd=c.toLowerCase();hfLastAt=now;
    hfArmedUntil=0;renderHf();
    toast("🎤 "+c);cmd(c);
  }
  function armWakeWindow(){
    hfArmedUntil=Date.now()+5000;renderHf();fire(.9);
    try{if(sfx)playConnChime();}catch(e){}
    toast("🟢 Sun raha hoon boss (5s)...");
    setTimeout(renderHf,5200);
  }
  function scheduleHfRestart(ms){
    if(hfTimer){clearTimeout(hfTimer);hfTimer=null;}
    if(!hfOn||listening)return;
    hfTimer=setTimeout(()=>{hfTimer=null;startHf();},ms);
  }
  function stopHf(){
    if(hfTimer){clearTimeout(hfTimer);hfTimer=null;}
    if(hfRec){try{hfRec.onend=null;hfRec.stop();}catch(e){}hfRec=null;}
    hfRunning=false;renderHf();
  }
  function startHf(){
    if(!hfOn||listening||!SR){renderHf();if(!SR&&hfOn)$("hfB").textContent="🎙️ Wake: N/A";return;}
    if(hfRec)return;
    try{
      const r=new SR();
      r.lang="en-IN";r.continuous=true;r.interimResults=true;
      r.onstart=()=>{hfRunning=true;renderHf();};
      r.onresult=e=>{
        hfBackoff=3000;
        for(let i=e.resultIndex;i<e.results.length;i++){
          const res=e.results[i];
          const tr=(res[0]&&res[0].transcript||"").trim();
          if(!tr)continue;
          const m=WAKE_RE.exec(tr);
          if(m){
            const rem=(m[1]||"").trim();
            if(rem&&res.isFinal)fireWakeCmd(rem);
            else if(!rem&&res.isFinal)armWakeWindow();
          }else if(res.isFinal&&Date.now()<hfArmedUntil){
            fireWakeCmd(tr);
          }
        }
      };
      r.onerror=e=>{
        const err=e&&e.error||"";
        hfRunning=false;hfRec=null;renderHf();
        if(!hfOn||listening)return;
        if(err==="not-allowed"||err==="service-not-allowed"){
          const wait=hfBackoff;hfBackoff=Math.min(30000,hfBackoff*2);
          toast("Mic permission allow karo — retry "+Math.round(wait/1000)+"s");
          scheduleHfRestart(wait);
        }else if(err==="network"){
          scheduleHfRestart(1800);
        }else{
          scheduleHfRestart(700);
        }
      };
      r.onend=()=>{hfRunning=false;hfRec=null;renderHf();if(hfOn&&!listening)scheduleHfRestart(350);};
      hfRec=r;r.start();
    }catch(e){hfRunning=false;hfRec=null;scheduleHfRestart(1500);}
  }
  $("hfB").onclick=()=>{
    hfOn=!hfOn;hfBackoff=3000;
    try{localStorage.setItem("igris_hf_wake",hfOn?"1":"0");}catch(e){}
    if(hfOn){startHf();toast("Hands-Free Wake Word ON ('igris' / 'arise')");}
    else{stopHf();toast("Hands-Free Wake Word OFF");}
  };
  $("micB").onclick=()=>{
    if(!SR){toast("Chrome mic unsupported here");return;}
    stopHf();
    if(!rec){
      rec=new SR();rec.lang="en-IN";rec.continuous=false;rec.interimResults=false;
      rec.onstart=()=>{listening=true;$("micB").textContent="🔴 Sun raha...";$("micB").classList.add("act");fire(.8);};
      rec.onend=()=>{listening=false;$("micB").textContent="🎤 Mic";$("micB").classList.remove("act");if(hfOn)scheduleHfRestart(450);};
      rec.onerror=()=>{listening=false;$("micB").textContent="🎤 Mic";$("micB").classList.remove("act");toast("Mic error - permission check karo");if(hfOn)scheduleHfRestart(900);};
      rec.onresult=e=>{const t=e.results[0][0].transcript.trim();if(t){toast("🎤 "+t);cmd(t);}};
    }
    if(listening){rec.stop();}else{try{rec.start();}catch(e){}}
  };
  async function loadVkStatus(){
    try{
      const j=await(await fetch("/config/status")).json();
      $("vkStat").textContent=j.configured?`Configured: ${j.provider} (${j.source})`:"Not configured — paste key below";
    }catch(e){$("vkStat").textContent="Status check failed";}
  }
  function escHtml(s){return String(s==null?"":s).replace(/[&<>"']/g,c=>({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));}
  $("vkB").onclick=()=>{$("vkBox").style.display="flex";loadVkStatus();};
  $("chB").onclick=()=>{$("chBox").style.display="flex";};
  $("chClose").onclick=()=>{$("chBox").style.display="none";};
  $("chRun").onclick=async()=>{
    const pgn=$("chPgn").value.trim();
    if(!pgn){$("chStat").textContent="PGN paste karo pehle.";return;}
    $("chStat").textContent="Analyzing game...";$("chRes").innerHTML="";
    try{
      const r=await fetch("/chess/review",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({pgn})});
      const j=await r.json();
      if(!j.ok){$("chStat").textContent="Error: "+(j.error||"failed");return;}
      const c=j.counts||{};
      $("chStat").textContent=`${j.engine} · Accuracy ${j.accuracy_pct}% · ${j.note||""}`;
      const evs=Array.isArray(j.eval_graph)?j.eval_graph:[];
      if(evs.length>1){
        const w=480,h=54,pts=evs.map((v,i)=>{const cl=Math.max(-800,Math.min(800,v));const x=(i/(evs.length-1))*w;const y=h/2-(cl/800)*(h/2-4);return `${x.toFixed(1)},${y.toFixed(1)}`;}).join(" ");
        $("chGraph").style.display="block";
        $("chGraph").innerHTML=`<svg width="100%" height="${h}" viewBox="0 0 ${w} ${h}"><line x1="0" y1="${h/2}" x2="${w}" y2="${h/2}" stroke="#334155" stroke-dasharray="4"/><polyline fill="none" stroke="#ffd54f" stroke-width="2" points="${pts}"/></svg>`;
      }
      const badges=`<div class="blk" style="display:flex;gap:8px;flex-wrap:wrap;justify-content:space-around"><span>💎 ${c.brilliant||0}</span><span>✅ ${c.best||0}</span><span>👍 ${c.good||0}</span><span>?! ${c.inaccuracy||0}</span><span>? ${c.mistake||0}</span><span>?? ${c.blunder||0}</span></div>`;
      const items=(j.top_missed_tactics||[]).map(m=>`<div class="blk">${escHtml(m.type.toUpperCase())} · ${escHtml(m.move)} (-${escHtml(m.cp_loss)} cp)${m.best?` · Best: <b>${escHtml(m.best)}</b>`:""}</div>`).join("");
      $("chRes").innerHTML=badges+(items||`<div class="blk">Clean game — koi major blunder nahi!</div>`);
    }catch(e){$("chStat").textContent="Review error.";}
  };
  $("chLoadPz").onclick=async()=>{
    $("chStat").textContent="Loading blunder puzzles...";
    try{
      const j=await(await fetch("/chess/puzzles")).json();
      const ws=Object.entries(j.weaknesses||{}).sort((a,b)=>b[1]-a[1]).slice(0,4).map(([k,v])=>`${escHtml(k)}: ${escHtml(v)}`).join(" · ");
      $("chStat").textContent=`Games: ${j.games_count||0}`+(ws?` · Weaknesses: ${ws}`:"");
      const ps=j.puzzles||[];
      $("chRes").innerHTML=ps.length?ps.slice(0,6).map(p=>`<div class="blk"><b>${escHtml(p.prompt)}</b><div style="color:var(--mut);font-size:.6rem;word-break:break-all;margin-top:2px">FEN: ${escHtml(p.fen)}</div><button class="btn" type="button" style="margin-top:4px;font-size:.6rem" onclick="this.textContent='${p.best?("Best: "+escHtml(p.best)):"Avoid "+escHtml(p.played)}'">Show Hint</button></div>`).join(""):`<div class="blk">Abhi koi blunder puzzle saved nahi hai — pehle ek game analyze karo.</div>`;
    }catch(e){$("chStat").textContent="Puzzle load error.";}
  };
  $("vkClose").onclick=()=>{$("vkBox").style.display="none";$("vkInp").value="";};
  $("vkSave").onclick=async()=>{
    const api_key=$("vkInp").value.trim(),provider=$("vkProv").value;
    if(!api_key){toast("API key enter karo");return;}
    try{
      const j=await(await fetch("/config/ai_key",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({provider,api_key})})).json();
      $("vkInp").value="";
      toast(j.reply||j.error||"Done");
      loadVkStatus();
    }catch(e){toast("Save error");}
  };
  renderHf();
  if(hfOn)setTimeout(startHf,600);
  if(new URLSearchParams(location.search).get("voice")==="1"){
    setTimeout(()=>{try{$("ci").focus();if(hfOn){startHf();armWakeWindow();}else{$("micB").click();}toast("🎤 Voice ready (Ctrl+Alt+I)");}catch(e){}},450);
  }
  let asEnabled=false;
  function renderAs(){
    const txt=asEnabled?"🚀 Startup: ON":"🚀 Startup: OFF";
    $("asB").textContent=txt;$("asB").classList.toggle("act",asEnabled);
    const sb=$("ssAsB");if(sb){sb.textContent=txt;sb.classList.toggle("act",asEnabled);}
  }
  async function loadAs(){try{const j=await(await fetch("/autostart")).json();asEnabled=!!j.enabled;renderAs();}catch(e){}}
  $("asB").onclick=async()=>{
    try{
      const j=await(await fetch("/autostart",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({enabled:!asEnabled})})).json();
      asEnabled=!!j.enabled;renderAs();toast(j.reply||"Done");
    }catch(e){toast("Startup toggle error");}
  };
  loadAs();
  const shellEl=$("sysShell");
  function setShell(on){
    shellEl.style.display=on?"block":"none";
    if(on){loadBrainPanels();poll();}
    else if(document.fullscreenElement){try{document.exitFullscreen();}catch(e){}}
  }
  $("sysB").onclick=()=>setShell(true);
  $("ssExit").onclick=()=>setShell(false);
  document.addEventListener("keydown",e=>{if(e.key==="Escape"&&shellEl.style.display==="block")setShell(false);});
  async function loadBrainPanels(){
    try{
      const tj=await(await fetch("/tasks")).json();
      const tl=$("ssTkList");tl.innerHTML="";
      const tasks=tj.tasks||[];
      if(!tasks.length){const e=document.createElement("div");e.style.color="var(--mut)";e.textContent="No tasks yet.";tl.appendChild(e);}
      tasks.forEach(tk=>{
        const row=document.createElement("div");row.style.cssText="display:flex;justify-content:space-between;align-items:center;gap:6px;padding:5px 7px;background:rgba(var(--rgb),.06);border-left:2px solid var(--c)";
        const lbl=document.createElement("label");lbl.style.cssText="display:flex;gap:6px;align-items:center;flex:1;cursor:pointer;"+(tk.done?"text-decoration:line-through;opacity:.55":"");
        const cb=document.createElement("input");cb.type="checkbox";cb.checked=!!tk.done;
        cb.onchange=async()=>{await fetch("/tasks",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({action:"toggle",id:tk.id})});loadBrainPanels();};
        const sp=document.createElement("span");sp.textContent=tk.text||"";
        lbl.appendChild(cb);lbl.appendChild(sp);
        const del=document.createElement("button");del.className="btn rd";del.textContent="✕";del.style.padding="2px 6px";
        del.onclick=async()=>{await fetch("/tasks",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({action:"delete",id:tk.id})});loadBrainPanels();};
        row.appendChild(lbl);row.appendChild(del);tl.appendChild(row);
      });
    }catch(e){}
    try{
      const mj=await(await fetch("/memory")).json();
      const ml=$("ssMmList");ml.innerHTML="";
      const mem=mj.memory||[];
      if(!mem.length){const e=document.createElement("div");e.style.color="var(--mut)";e.textContent="No memory facts saved.";ml.appendChild(e);}
      mem.forEach(m=>{
        const row=document.createElement("div");row.style.cssText="display:flex;justify-content:space-between;align-items:center;gap:6px;padding:5px 7px;background:rgba(var(--rgb),.06);border-left:2px solid var(--c)";
        const sp=document.createElement("span");sp.style.flex="1";sp.textContent=m.text||"";
        const del=document.createElement("button");del.className="btn rd";del.textContent="✕";del.style.padding="2px 6px";
        del.onclick=async()=>{await fetch("/memory",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({action:"delete",id:m.id})});loadBrainPanels();};
        row.appendChild(sp);row.appendChild(del);ml.appendChild(row);
      });
    }catch(e){}
  }
  $("ssTkAdd").onclick=async()=>{const v=$("ssTkIn").value.trim();if(!v)return;$("ssTkIn").value="";await fetch("/tasks",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({action:"add",text:v})});loadBrainPanels();};
  $("ssMmAdd").onclick=async()=>{const v=$("ssMmIn").value.trim();if(!v)return;$("ssMmIn").value="";await fetch("/memory",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({action:"add",text:v})});loadBrainPanels();};
  if(new URLSearchParams(location.search).get("shell")==="1"){setShell(true);}
  async function poll(){
    try{
      const s=await(await fetch("/status")).json();
      if(typeof s.last_seq==="number"&&s.last_seq>seenSeq){
        const first=(seenSeq===0); seenSeq=s.last_seq;
        if(!first){
          $("rep").textContent="» "+s.last_cmd+" → "+s.last_reply;
          toast((s.last_cmd==="WhatsApp"?"":"⚔️ ")+s.last_reply);
          fire(1.75);
          if(sfx&&s.last_cmd!=="WhatsApp"){playConnChime();dataTicks(4);speakHUD(s.last_reply);}
        }
      }
      $("cpuV").textContent=s.cpu+"%";$("cpuR").setAttribute("stroke-dashoffset",String(194.8*(1-s.cpu/100)));
      $("ramV").textContent=s.ram+"%";$("ramR").setAttribute("stroke-dashoffset",String(219.9*(1-s.ram/100)));
      $("batV").textContent=s.bat+"%";$("batR").setAttribute("stroke-dashoffset",String(182.2*(1-s.bat/100)));
      $("dskV").textContent=s.disk_gb+" GB";$("hst").textContent=s.host;$("netV").textContent=s.net_kb+" KB/s";
      if(shellEl.style.display==="block"){
        $("ssCpu").textContent=s.cpu+"%";$("ssRam").textContent=s.ram+"%";$("ssDsk").textContent=s.disk_gb+" GB";$("ssNet").textContent=s.net_kb+" KB/s";$("ssPcBat").textContent=s.bat+"%";
        const wb=$("ssWake");if(wb)wb.textContent=$("hfB").textContent;
        const ph=s.phone||{};const ago=ph.last_seen?(Date.now()/1000-ph.last_seen):999999;const online=ago<120;
        const ps=$("ssPhStat");ps.textContent=online?"● Connected":"● Offline";ps.style.color=online?"#7dffb3":"#fca5a5";
        $("ssPhDev").textContent=ph.device||"Phone";
        $("ssPhBat").textContent=(ph.battery>=0)?(ph.battery+"%"):"--%";
        $("ssPhChg").textContent=ph.charging?"⚡ Charging":"";
        $("ssPhSeen").textContent=ph.last_seen?(Math.max(0,Math.round(ago))+"s ago"):"Never";
      }
      if(s.theme&&s.theme!==cur)setTh(s.theme);
      nh.shift();nh.push(s.net_kb);
      ng.clearRect(0,0,220,44);const pk=Math.max(...nh,20);ng.strokeStyle=TH[cur].c;ng.lineWidth=1.6;ng.beginPath();nh.forEach((v,i)=>{const x=i/31*220,y=40-(v/pk)*34;i?ng.lineTo(x,y):ng.moveTo(x,y);});ng.stroke();
    }catch(e){}
    try{const fl=await(await fetch("/files")).json();$("fc").textContent=fl.length;$("fl").innerHTML=fl.map(f=>`<li class="fi"><span class="fn">${escHtml(f.name)}</span><span style="color:var(--mut)">${escHtml(f.size)}</span></li>`).join("");}catch(e){}
  }
  setInterval(()=>{const d=new Date();$("clk").textContent=d.toTimeString().slice(0,8);const u=Math.floor((Date.now()-t0)/1000);$("upt").textContent=String(Math.floor(u/3600)).padStart(2,"0")+":"+String(Math.floor(u%3600/60)).padStart(2,"0")+":"+String(u%60).padStart(2,"0");},1000);
  setInterval(()=>{poll();if(shellEl.style.display==="block")loadBrainPanels();},2200);poll();
  // Live Open-Meteo weather (Pune)
  fetch("https://api.open-meteo.com/v1/forecast?latitude=18.5204&longitude=73.8567&current=temperature_2m,relative_humidity_2m,wind_speed_10m&daily=temperature_2m_max,temperature_2m_min&timezone=Asia%2FKolkata").then(r=>r.json()).then(j=>{if(j.current){$("wTmp").textContent=Math.round(j.current.temperature_2m)+"°C";$("wMeta").innerHTML="Humidity: "+j.current.relative_humidity_2m+"%<br>Wind: "+j.current.wind_speed_10m+" km/h";$("wCnd").textContent="Live";}}).catch(()=>{});

  // 100x Hyper-Engine Animation Canvas
  const cv=$("cv"),ctx=cv.getContext("2d"); let w=0,h=0,r1=0,r2=0,r3=0,sw=[],sp=[],pts=[],nodes=[],echoes=[];
  for(let i=0;i<320;i++){const a=Math.random()*Math.PI*2,r=.32+Math.random()*1.65;pts.push({a,r,pa:a,s:(.002+Math.random()*.011)*(Math.random()>.2?1:-1),z:Math.random(),sz:.6+Math.random()*2.2});}
  for(let i=0;i<8;i++)nodes.push({a:i/8*Math.PI*2,r:1.22+Math.random()*.28,s:(.003+Math.random()*.004)*(i%2?1:-1),id:"0x"+(0xA0+i*13).toString(16).toUpperCase()});
  // IGRIS · ARISE Crystalline Geodesic Constellation Ball (matches phone WakeOrb exactly!)
  const hexCenters=[],hexLinks=[],hexTris=[],HEX_N=68,PHI=Math.PI*(3-Math.sqrt(5));
  for(let i=0;i<HEX_N;i++){
    const y=1-(i/(HEX_N-1))*2,rad=Math.sqrt(Math.max(0,1-y*y)),th=PHI*i;
    const nx=Math.cos(th)*rad,ny=y,nz=Math.sin(th)*rad;
    hexCenters.push({nx,ny,nz,ph:i*0.31});
  }
  const adj=Array.from({length:HEX_N},()=>new Set());
  for(let i=0;i<HEX_N;i++){
    for(let j=i+1;j<HEX_N;j++){
      const d=Math.hypot(hexCenters[i].nx-hexCenters[j].nx,hexCenters[i].ny-hexCenters[j].ny,hexCenters[i].nz-hexCenters[j].nz);
      if(d<0.64){hexLinks.push([i,j]);adj[i].add(j);adj[j].add(i);}
    }
  }
  // Build translucent triangular crystal facets from connected triples
  for(let i=0;i<HEX_N;i++){
    for(const j of adj[i]){
      if(j<=i)continue;
      for(const k of adj[j]){
        if(k<=j||!adj[i].has(k))continue;
        hexTris.push([i,j,k]);
      }
    }
  }
  function rot3(x,y,z,ax,ay){
    const cy=Math.cos(ay),sy=Math.sin(ay),x1=x*cy+z*sy,z1=-x*sy+z*cy;
    const cx=Math.cos(ax),sx=Math.sin(ax),y2=y*cx-z1*sx,z2=y*sx+z1*cx;
    return [x1,y2,z2];
  }
  function rsz(){const d=Math.min(devicePixelRatio||1,2);w=innerWidth;h=innerHeight;cv.width=w*d;cv.height=h*d;ctx.setTransform(d,0,0,d,0,0);}
  addEventListener("resize",rsz);rsz();
  addEventListener("mousemove",e=>{tx=(e.clientX/Math.max(1,w)-.5)*2;ty=(e.clientY/Math.max(1,h)-.5)*2;});
  function fire(p){
    pulse=Math.max(pulse,p);shake=Math.max(shake,p*7.5);
    const ox=w>1024?w*.455:w*.5,oy=w>1024?h*.49:185;
    sw.push({r:36,a:.98,lw:4},{r:14,a:.78,lw:2.2});
    for(let i=0;i<56;i++){const a=Math.random()*Math.PI*2,v=3.5+Math.random()*13;sp.push({x:ox,y:oy,vx:Math.cos(a)*v,vy:Math.sin(a)*v,l:1,sz:1.4+Math.random()*1.8});}
  }
  cv.onclick=()=>{if(!sfx){sfx=true;$("sfxB").textContent="🔊 SFX";$("sfxB").classList.add("act");initA();}blade(true);fire(1.85);toast("⚡ HYPER PULSE FIRED");};

  let tm=0,ecTm=0;
  function draw(){
    ctx.clearRect(0,0,w,h);
    mx+=(tx-mx)*.08;my+=(ty-my)*.08;pulse*=.915;shake*=.84;
    const baseSp=.012+(od?.048:0)+pulse*.042; tm+=baseSp; r1+=baseSp*.68; r2-=baseSp*1.32; r3+=baseSp*2.15;
    ecTm+=baseSp; if(ecTm>(od?.65:1.45)){ecTm=0;echoes.push({r:24,a:.45});}
    const cx=(w>1024?w*.455:w*.5)+mx*22+(Math.random()-.5)*shake;
    const cy=(w>1024?h*.49:185)+my*16+(Math.random()-.5)*shake;
    const R=Math.min(w,h)*(w>1024?.265:.25)*(1+pulse*.062), t=TH[cur], rgb=t.r;

    // 1. Perspective radial warp grid & corner crosshair reticles
    ctx.save();ctx.strokeStyle="rgba("+rgb+",.09)";ctx.lineWidth=1;
    for(let i=0;i<12;i++){const a=i/12*Math.PI*2+r1*.08;ctx.beginPath();ctx.moveTo(cx+Math.cos(a)*R*1.12,cy+Math.sin(a)*R*1.12);ctx.lineTo(cx+Math.cos(a)*R*2.4,cy+Math.sin(a)*R*2.4);ctx.stroke();}
    ctx.strokeStyle="rgba("+rgb+",.28)";ctx.lineWidth=1.5;
    const bx=R*1.48,by=R*1.28,bl=22;
    [[-1,-1],[1,-1],[-1,1],[1,1]].forEach(([sx,sy])=>{const px=cx+sx*bx,py=cy+sy*by;ctx.beginPath();ctx.moveTo(px,py-sy*bl);ctx.lineTo(px,py);ctx.lineTo(px-sx*bl,py);ctx.stroke();});
    ctx.restore();

    // 2. Perspective PCB circuit traces + glowing racing data packets
    ctx.save();ctx.strokeStyle="rgba("+rgb+",.22)";ctx.lineWidth=1.5;
    const lines=[[[w*.05,h*.27],[w*.2,h*.27],[cx-R*.95,cy-R*.42]],[[w*.07,h*.56],[w*.22,h*.56],[cx-R*.98,cy+R*.26]],[[cx+R*.88,cy-R*.36],[w*.69,h*.26],[w*.82,h*.26]],[[cx+R*.92,cy+R*.24],[w*.67,h*.61],[w*.82,h*.61]]];
    lines.forEach((L,idx)=>{
      ctx.beginPath();ctx.moveTo(L[0][0],L[0][1]);ctx.lineTo(L[1][0],L[1][1]);ctx.lineTo(L[2][0],L[2][1]);ctx.stroke();
      for(let p=0;p<2;p++){const u=(tm*1.45+idx*.24+p*.5)%1;const px=u<.5?L[0][0]+(L[1][0]-L[0][0])*u*2:L[1][0]+(L[2][0]-L[1][0])*(u-.5)*2;const py=u<.5?L[0][1]+(L[1][1]-L[0][1])*u*2:L[1][1]+(L[2][1]-L[1][1])*(u-.5)*2;ctx.shadowColor=t.h;ctx.shadowBlur=10;ctx.fillStyle=t.h;ctx.beginPath();ctx.arc(px,py,3,0,Math.PI*2);ctx.fill();}
    });
    ctx.shadowBlur=0;ctx.restore();

    // 3. Ambient Expanding Sonar Echo Rings
    for(let i=echoes.length-1;i>=0;i--){const e=echoes[i];e.r+=od?5.5:2.4;e.a*=.972;ctx.strokeStyle="rgba("+rgb+","+e.a+")";ctx.lineWidth=1.6;ctx.beginPath();ctx.arc(cx,cy,e.r,0,Math.PI*2);ctx.stroke();if(e.a<.02||e.r>R*2.2)echoes.splice(i,1);}

    // 4. Deep Volumetric Core Halo
    const hg=ctx.createRadialGradient(cx,cy,R*.03,cx,cy,R*2.18);
    hg.addColorStop(0,"rgba(255,255,255,.68)");hg.addColorStop(.16,"rgba("+rgb+",.48)");hg.addColorStop(.45,"rgba("+rgb+",.14)");hg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=hg;ctx.beginPath();ctx.arc(cx,cy,R*2.18,0,Math.PI*2);ctx.fill();

    // 5. Precision 120-Tick Vernier Compass Ring + Degree Labels
    ctx.save();ctx.translate(cx,cy);ctx.rotate(-r1*.18);
    for(let i=0;i<120;i++){const a=i/120*Math.PI*2;const maj=i%10===0,mid=i%5===0;const len=maj?12:mid?7:3.5;ctx.strokeStyle=maj?t.h:"rgba("+rgb+","+(mid?.55:.24)+")";ctx.lineWidth=maj?1.8:1;ctx.beginPath();ctx.moveTo(Math.cos(a)*R*1.02,Math.sin(a)*R*1.02);ctx.lineTo(Math.cos(a)*(R*1.02+len),Math.sin(a)*(R*1.02+len));ctx.stroke();}
    ctx.font="600 9px monospace";ctx.fillStyle="rgba("+rgb+",.75)";ctx.textAlign="center";ctx.textBaseline="middle";
    [0,90,180,270].forEach(dg=>{const a=dg*Math.PI/180;ctx.fillText(String(dg).padStart(3,"0")+"°",Math.cos(a)*R*1.38,Math.sin(a)*R*1.38);});
    ctx.restore();

    // 6. Outer Audio-Reactive Radial Spectrum Bars (96 bars with glowing tips)
    ctx.save();ctx.translate(cx,cy);
    for(let i=0;i<96;i++){const a=i/96*Math.PI*2+r1*.24;const wv=Math.abs(Math.sin(tm*5.2+i*.46))*Math.abs(Math.cos(tm*2.4-i*.25));const len=5+wv*(od?54:28)+pulse*28;const x1=Math.cos(a)*R*1.09,y1=Math.sin(a)*R*1.09,x2=Math.cos(a)*(R*1.09+len),y2=Math.sin(a)*(R*1.09+len);ctx.strokeStyle=i%8===0?t.h:"rgba("+rgb+","+(0.28+wv*.65)+")";ctx.lineWidth=i%8===0?2.6:1.3;ctx.beginPath();ctx.moveTo(x1,y1);ctx.lineTo(x2,y2);ctx.stroke();if(wv>.65){ctx.fillStyle=t.h;ctx.beginPath();ctx.arc(x2,y2,1.6,0,Math.PI*2);ctx.fill();}}
    ctx.restore();

    // 7. Dual Glowing Energy Spiral Ribbons
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r1*.85);
    for(let rib=0;rib<2;rib++){ctx.beginPath();for(let s=0;s<=48;s++){const u=s/48,ang=u*Math.PI*1.35+rib*Math.PI,rad=R*(.36+.62*u)+Math.sin(tm*4+u*8)*R*.03;const px=Math.cos(ang)*rad,py=Math.sin(ang)*rad;s?ctx.lineTo(px,py):ctx.moveTo(px,py);}ctx.strokeStyle="rgba("+rgb+","+(od?.62:.34)+")";ctx.lineWidth=2.6;ctx.shadowColor=t.c;ctx.shadowBlur=14;ctx.stroke();}
    ctx.shadowBlur=0;ctx.restore();

    // 8. Radar Sweep Cone (Dual Layered)
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r1*1.15);const swg=ctx.createLinearGradient(0,0,R,0);swg.addColorStop(0,"rgba("+rgb+",.34)");swg.addColorStop(1,"rgba("+rgb+",0)");ctx.fillStyle=swg;ctx.beginPath();ctx.moveTo(0,0);ctx.arc(0,0,R*.98,-.38,0);ctx.closePath();ctx.fill();ctx.strokeStyle=t.h;ctx.lineWidth=1.4;ctx.beginPath();ctx.moveTo(0,0);ctx.lineTo(R*.98,0);ctx.stroke();ctx.restore();

    // 9. Triple Signature Red Accent Arcs (Stark Expo 2010 vibe!)
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r2*.82);ctx.strokeStyle="#ff3838";ctx.shadowColor="#ff3838";ctx.shadowBlur=16;ctx.lineWidth=3.6;ctx.beginPath();ctx.arc(0,0,R*.95,Math.PI*1.02,Math.PI*1.56);ctx.stroke();ctx.beginPath();ctx.arc(0,0,R*.95,Math.PI*.1,Math.PI*.36);ctx.stroke();ctx.lineWidth=2;ctx.beginPath();ctx.arc(0,0,R*.89,Math.PI*.56,Math.PI*.74);ctx.stroke();ctx.shadowBlur=0;ctx.restore();

    // 10. 12 Spinning Curved Turbine Blades with specular rims
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r2*.78);
    for(let i=0;i<12;i++){ctx.save();ctx.rotate(i/12*Math.PI*2);const bg=ctx.createLinearGradient(R*.38,0,R*.86,0);bg.addColorStop(0,"rgba("+rgb+",.95)");bg.addColorStop(.52,t.c);bg.addColorStop(1,"rgba("+rgb+",.06)");ctx.fillStyle=bg;ctx.beginPath();ctx.moveTo(R*.38,-R*.036);ctx.quadraticCurveTo(R*.64,-R*.16,R*.86,-R*.04);ctx.lineTo(R*.83,R*.056);ctx.quadraticCurveTo(R*.62,-R*.02,R*.38,R*.048);ctx.closePath();ctx.fill();ctx.strokeStyle="rgba(255,255,255,.32)";ctx.lineWidth=.8;ctx.stroke();ctx.restore();}
    ctx.restore();

    // 11. True 3D Tilted Gimbal Gyroscope Ellipses (3 axes)
    ctx.save();ctx.translate(cx,cy);
    [{rx:R*1.02,ry:R*(.22+Math.sin(r1)*.14),rot:r1*.72+mx*.32},{rx:R*.86,ry:R*(.28+Math.cos(r2)*.15),rot:r2*.62-my*.36},{rx:R*.68,ry:R*(.24+Math.sin(r3*.4)*.14),rot:-r1*.5+mx*.22}].forEach((g,idx)=>{ctx.save();ctx.rotate(g.rot);ctx.strokeStyle="rgba("+rgb+","+(idx===2?.62:.48)+")";ctx.lineWidth=idx===2?1.5:1.9;ctx.setLineDash([26,10,5,10]);ctx.beginPath();ctx.ellipse(0,0,g.rx,Math.max(8,g.ry),0,0,Math.PI*2);ctx.stroke();ctx.restore();});
    ctx.setLineDash([]);ctx.restore();

    // 12. Thick Counter-Rotating Segmented Plasma Coils
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r1*1.2);
    for(let i=0;i<8;i++){ctx.strokeStyle=t.h;ctx.shadowColor=t.c;ctx.shadowBlur=10;ctx.lineWidth=6.2;ctx.beginPath();ctx.arc(0,0,R*.72,i/8*Math.PI*2+.1,(i+1)/8*Math.PI*2-.1);ctx.stroke();}
    ctx.shadowBlur=0;ctx.restore();

    // 13. Interlocking Hexagonal Armor Aperture Iris
    ctx.save();ctx.translate(cx,cy);ctx.rotate(-r2*.42);
    const iris=1+.08*Math.sin(tm*3)+pulse*.14;
    ctx.strokeStyle="rgba("+rgb+",.75)";ctx.lineWidth=2.2;
    ctx.beginPath();for(let i=0;i<6;i++){const a=i/6*Math.PI*2;const px=Math.cos(a)*R*.42*iris,py=Math.sin(a)*R*.42*iris;i?ctx.lineTo(px,py):ctx.moveTo(px,py);}ctx.closePath();ctx.stroke();
    ctx.restore();

    // 14. High-RPM Aperture + Triangle Core
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r3);
    ctx.strokeStyle="#fff";ctx.shadowColor=t.h;ctx.shadowBlur=18;ctx.lineWidth=3.4;ctx.beginPath();
    for(let i=0;i<3;i++){const a=i/3*Math.PI*2-Math.PI/2;const px=Math.cos(a)*R*.27,py=Math.sin(a)*R*.27;i?ctx.lineTo(px,py):ctx.moveTo(px,py);}
    ctx.closePath();ctx.stroke();
    const cg=ctx.createRadialGradient(0,0,1,0,0,R*.28);cg.addColorStop(0,"#fff");cg.addColorStop(.4,t.h);cg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=cg;ctx.beginPath();ctx.arc(0,0,R*.28,0,Math.PI*2);ctx.fill();
    ctx.shadowBlur=0;ctx.restore();

    // 15. Dual Horizontal Anamorphic Flares
    [-R*.28,0].forEach((dy,i)=>{const fw=R*(i?3.1:2.2)+pulse*110;const fg=ctx.createLinearGradient(cx-fw,cy+dy,cx+fw,cy+dy);fg.addColorStop(0,"rgba("+rgb+",0)");fg.addColorStop(.5,"rgba(255,255,255,"+(i?.46:.28)+")");fg.addColorStop(1,"rgba("+rgb+",0)");ctx.fillStyle=fg;ctx.fillRect(cx-fw,cy+dy-2,fw*2,4);});

    // 15.5. IGRIS · ARISE Crystalline Geodesic Mesh Ball + Nested Spinning Hexagon Core
    const sphR=R*(0.96+Math.sin(tm*2.1)*.035+pulse*.12+(od?.08:0));
    const ax=Math.sin(tm*.28)*.42+my*.65,ay=tm*(od?.82:.36)+mx*.85;
    const fov=sphR*3.6,projC=[];
    for(let i=0;i<HEX_N;i++){
      const hc=hexCenters[i],[cx3,cy3,cz3]=rot3(hc.nx,hc.ny,hc.nz,ax,ay);
      const sc=fov/(fov-cz3*sphR);
      projC.push([cx+cx3*sphR*sc,cy+cy3*sphR*sc,cz3,hc.ph]);
    }
    ctx.save();
    // Translucent crystal facets connecting neighboring vertices
    for(let k=0;k<hexTris.length;k++){
      const a=projC[hexTris[k][0]],b=projC[hexTris[k][1]],c3=projC[hexTris[k][2]];
      const zm=(a[2]+b[2]+c3[2])/3;
      if(zm<-0.35)continue;
      const d=(zm+1)*.5,wave=.5+.5*Math.sin(tm*2.8-a[3]);
      ctx.fillStyle="rgba("+rgb+","+((0.025+wave*.06)*d*(od?1.5:1)).toFixed(3)+")";
      ctx.beginPath();ctx.moveTo(a[0],a[1]);ctx.lineTo(b[0],b[1]);ctx.lineTo(c3[0],c3[1]);ctx.closePath();ctx.fill();
    }
    // Crisp razor-thin connecting wireframe lines across the entire geodesic ball
    for(let k=0;k<hexLinks.length;k++){
      const a=projC[hexLinks[k][0]],b=projC[hexLinks[k][1]];
      const zm=(a[2]+b[2])*.5,d=(zm+1)*.5;
      const al=(0.08+d*(od?.52:.36)).toFixed(3);
      ctx.strokeStyle="rgba("+rgb+","+al+")";
      ctx.lineWidth=zm>0?1.15:0.65;
      ctx.beginPath();ctx.moveTo(a[0],a[1]);ctx.lineTo(b[0],b[1]);ctx.stroke();
    }
    // Bright star-like junction nodes at every vertex
    for(let i=0;i<HEX_N;i++){
      const p=projC[i],d=(p[2]+1)*.5;
      const tw=.65+.35*Math.sin(tm*4.5+p[3]*2);
      const rad=(0.9+d*2.3)*tw;
      if(p[2]>0.25){ctx.shadowColor=t.h;ctx.shadowBlur=10;}else{ctx.shadowBlur=0;}
      ctx.fillStyle=p[2]>0.15?"#fff":"rgba("+rgb+","+(.35+d*.55)+")";
      ctx.beginPath();ctx.arc(p[0],p[1],rad,0,Math.PI*2);ctx.fill();
    }
    ctx.shadowBlur=0;
    // Nested concentric glowing spinning hexagons right in the heart (exact IGRIS · ARISE signature!)
    ctx.translate(cx,cy);
    [.34,.24,.155].forEach((fr,idx)=>{
      ctx.save();ctx.rotate((idx%2?-r2:r1)*(0.9+idx*.45));
      ctx.strokeStyle=idx===2?"#fff":(idx===1?t.h:"rgba("+rgb+",.85)");
      ctx.shadowColor=t.h;ctx.shadowBlur=idx===2?20:12;
      ctx.lineWidth=idx===2?2.8:(idx===1?2:1.5);
      ctx.beginPath();
      for(let s=0;s<6;s++){const a=s/6*Math.PI*2;const px=Math.cos(a)*R*fr*(1+pulse*.1),py=Math.sin(a)*R*fr*(1+pulse*.1);s?ctx.lineTo(px,py):ctx.moveTo(px,py);}
      ctx.closePath();ctx.stroke();
      ctx.restore();
    });
    ctx.restore();

    // 16. Orbiting Holographic Constellation Nodes + Connecting Beams
    const np=[];
    ctx.save();ctx.font="600 8px monospace";ctx.textAlign="center";
    nodes.forEach(nd=>{nd.a+=nd.s*(od?2.5:1);const px=cx+Math.cos(nd.a)*R*nd.r,py=cy+Math.sin(nd.a)*R*nd.r*.88;np.push([px,py]);ctx.fillStyle=t.h;ctx.shadowColor=t.c;ctx.shadowBlur=8;ctx.beginPath();ctx.arc(px,py,3,0,Math.PI*2);ctx.fill();ctx.shadowBlur=0;ctx.fillStyle="rgba("+rgb+",.7)";ctx.fillText(nd.id,px,py-9);});
    ctx.strokeStyle="rgba("+rgb+",.18)";ctx.lineWidth=1;
    for(let i=0;i<np.length;i++){const j=(i+1)%np.length;ctx.beginPath();ctx.moveTo(np[i][0],np[i][1]);ctx.lineTo(np[j][0],np[j][1]);ctx.stroke();}
    ctx.restore();

    // 17. Jagged Plasma Lightning Arcs
    const acnt=od?6:(pulse>.3?4:2);
    if(Math.random()<(od?.92:.52+pulse*.45)){for(let k=0;k<acnt;k++){const a=Math.random()*Math.PI*2;ctx.strokeStyle=t.h;ctx.shadowColor=t.c;ctx.shadowBlur=12;ctx.lineWidth=1.8;ctx.beginPath();ctx.moveTo(cx+Math.cos(a)*R*.18,cy+Math.sin(a)*R*.18);for(let s=1;s<8;s++){const fr=s/8;ctx.lineTo(cx+Math.cos(a)*R*(.18+.78*fr)+(Math.random()-.5)*28,cy+Math.sin(a)*R*(.18+.78*fr)+(Math.random()-.5)*28);}ctx.stroke();}ctx.shadowBlur=0;}

    // 18. 320 Orbiting Plasma Warp Particles with Motion Trails
    pts.forEach(p=>{
      p.pa=p.a;p.a+=p.s*(od?3.6:1.35)+pulse*.02;const pr=R*p.r*(1+pulse*.07);
      const x1=cx+Math.cos(p.pa)*pr,y1=cy+Math.sin(p.pa)*pr*.88,x2=cx+Math.cos(p.a)*pr,y2=cy+Math.sin(p.a)*pr*.88;
      if(od||pulse>.25){ctx.strokeStyle=p.z>.7?t.h:"rgba("+rgb+",.42)";ctx.lineWidth=p.sz*.75;ctx.beginPath();ctx.moveTo(x1,y1);ctx.lineTo(x2,y2);ctx.stroke();}
      else{ctx.fillStyle=p.z>.7?t.h:"rgba("+rgb+",.55)";ctx.beginPath();ctx.arc(x2,y2,p.sz,0,Math.PI*2);ctx.fill();}
    });

    // 19. Dual Shockwaves & 56 Directional Hot Sparks
    for(let i=sw.length-1;i>=0;i--){sw[i].r+=20;sw[i].a*=.89;ctx.strokeStyle="rgba("+rgb+","+sw[i].a+")";ctx.lineWidth=sw[i].lw||3;ctx.beginPath();ctx.arc(cx,cy,sw[i].r,0,Math.PI*2);ctx.stroke();if(sw[i].a<.03)sw.splice(i,1);}
    for(let i=sp.length-1;i>=0;i--){const q=sp[i];ctx.strokeStyle=q.l>.5?t.h:"rgba("+rgb+","+q.l+")";ctx.lineWidth=q.sz||2;ctx.beginPath();ctx.moveTo(q.x,q.y);q.x+=q.vx;q.y+=q.vy;q.vx*=.955;q.vy*=.955;q.l-=.022;ctx.lineTo(q.x,q.y);ctx.stroke();if(q.l<=0)sp.splice(i,1);}
    requestAnimationFrame(draw);
  }
  draw();
})();
</script>
</body>
</html>
"""



def current_hud_html():
    try:
        if os.path.isfile(HUD_CACHE):
            txt = open(HUD_CACHE, "r", encoding="utf-8").read()
            if "</html>" in txt and len(txt) > 1000:
                return txt
    except Exception:
        pass
    return HUD_HTML


def current_hud_hash():
    return hashlib.sha256(current_hud_html().encode("utf-8")).hexdigest()[:12]


def smart_update_hud():
    """Fetch latest pc/igris_pc.py from GitHub raw (zero API limit) & hot-update HUD cache."""
    url = f"{RAW_PY_URL}?t={int(time.time())}"
    with urllib.request.urlopen(url, timeout=12) as resp:
        py_src = resp.read().decode("utf-8", "replace")
    m = re.search(r'HUD_HTML\s*=\s*r"""(.*?)"""', py_src, re.S)
    if not m:
        return {"ok": False, "reply": "Remote HUD block not found"}
    new_html = m.group(1)
    new_hash = hashlib.sha256(new_html.encode("utf-8")).hexdigest()[:12]
    vm = re.search(r"""VERSION\s*=\s*['"]([^'"]+)['"]""", py_src)
    new_ver = vm.group(1) if vm else "latest"
    if new_hash == current_hud_hash():
        return {"ok": True, "updated": False, "version": new_ver, "reply": f"Already latest ({new_ver})"}
    os.makedirs(CACHE_DIR, exist_ok=True)
    with open(HUD_CACHE, "w", encoding="utf-8") as f:
        f.write(new_html)
    with open(VER_CACHE, "w", encoding="utf-8") as f:
        f.write(new_ver)
    # If running as raw .py (not frozen PyInstaller exe), update script itself too
    try:
        if not getattr(sys, "frozen", False):
            me = os.path.abspath(__file__)
            if os.path.isfile(me):
                with open(me, "w", encoding="utf-8") as f:
                    f.write(py_src)
    except Exception:
        pass
    STATE["last_reply"] = f"Smart Updated to {new_ver}! Reloading..."
    return {"ok": True, "updated": True, "version": new_ver, "reply": f"Updated to {new_ver}! Reloading..."}


def check_update_status():
    try:
        url = f"{RAW_PY_URL}?t={int(time.time())}"
        with urllib.request.urlopen(url, timeout=8) as resp:
            py_src = resp.read().decode("utf-8", "replace")
        m = re.search(r'HUD_HTML\s*=\s*r"""(.*?)"""', py_src, re.S)
        vm = re.search(r"""VERSION\s*=\s*['"]([^'"]+)['"]""", py_src)
        new_ver = vm.group(1) if vm else "latest"
        if not m:
            return {"ok": False, "has_update": False, "reply": "Check failed"}
        new_hash = hashlib.sha256(m.group(1).encode("utf-8")).hexdigest()[:12]
        has_upd = new_hash != current_hud_hash()
        return {"ok": True, "has_update": has_upd, "version": new_ver, "reply": f"Update {new_ver} available!" if has_upd else f"Up to date ({new_ver})"}
    except Exception as e:
        return {"ok": False, "has_update": False, "reply": f"Offline: {e}"}


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):
        pass

    def _send(self, code, data, ctype="application/json"):
        body = data if isinstance(data, bytes) else data.encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):
        p = urllib.parse.urlparse(self.path).path
        if p in ("/", "/hud"):
            self._send(200, current_hud_html(), "text/html; charset=utf-8")
        elif p == "/status":
            self._send(200, json.dumps(STATE))
        elif p == "/files":
            self._send(200, json.dumps(list_downloads()))
        elif p == "/check_update":
            self._send(200, json.dumps(check_update_status()))
        elif p == "/clipboard":
            res = get_clipboard()
            self._send(200, json.dumps(res))
        elif p == "/screen_vision":
            res = analyze_screen_vision()
            self._send(200, json.dumps(res))
        elif p == "/beam/latest_screenshot":
            shot_path = get_latest_screenshot_path()
            if shot_path and os.path.isfile(shot_path):
                with open(shot_path, "rb") as f:
                    data = f.read()
                self.send_response(200)
                self.send_header("Content-Type", "image/png")
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("X-Filename", os.path.basename(shot_path))
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            else:
                self._send(404, json.dumps({"ok": False, "error": "No screenshot saved yet", "reply": "PC par abhi koi screenshot saved nahi hai."}))
        elif p == "/config/status":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
            else:
                self._send(200, json.dumps(get_ai_config_status()))
        elif p == "/autostart":
            self._send(200, json.dumps({"ok": True, "enabled": is_autostart_enabled()}))
        elif p == "/tasks":
            self._send(200, json.dumps({"ok": True, "tasks": load_brain()["tasks"]}))
        elif p == "/memory":
            self._send(200, json.dumps({"ok": True, "memory": load_brain()["memory"]}))
        elif p == "/phone_notif/last":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
            else:
                self._send(200, json.dumps({"ok": True, "notif": dict(LAST_NOTIF), "reply": get_last_notif_reply()}))
        elif p == "/backup":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
            else:
                res = load_phone_backup()
                self._send(200 if res.get("ok") else 404, json.dumps(res))
        elif p == "/chess/puzzles":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
            else:
                self._send(200, json.dumps(get_chess_puzzles()))
        elif p == "/chess/journal":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
            else:
                self._send(200, json.dumps(get_chess_journal()))
        elif p == "/sfx/custom":
            if os.path.isfile(SFX_CACHE):
                with open(SFX_CACHE, "rb") as f:
                    self._send(200, f.read(), "audio/mpeg")
            else:
                self._send(404, json.dumps({"error": "no custom mp3"}))
        else:
            self._send(404, json.dumps({"error": "not found"}))

    def do_HEAD(self):
        p = urllib.parse.urlparse(self.path).path
        if p == "/sfx/custom" and os.path.isfile(SFX_CACHE):
            self.send_response(200)
            self.send_header("Content-Type", "audio/mpeg")
            self.send_header("Content-Length", str(os.path.getsize(SFX_CACHE)))
            self.end_headers()
        else:
            self.send_response(404)
            self.end_headers()

    def do_POST(self):
        p = urllib.parse.urlparse(self.path)
        try:
            ln = int(self.headers.get("Content-Length", 0))
        except ValueError:
            ln = 0
        if p.path == "/beam/upload":
            if ln > MAX_BEAM_BYTES:
                self._send(413, json.dumps({"ok": False, "error": "File exceeds 50 MB limit", "reply": "File 50 MB limit se badi hai."}))
                return
            raw_body = self.rfile.read(ln) if ln > 0 else b""
            try:
                ctype = (self.headers.get("Content-Type") or "").lower()
                qs = urllib.parse.parse_qs(p.query)
                if "application/json" in ctype:
                    j = json.loads(raw_body.decode("utf-8") or "{}")
                    fname = j.get("filename", "")
                    data_bytes = base64.b64decode(j.get("data_b64", ""))
                else:
                    fname = (qs.get("name") or [""])[0] or self.headers.get("X-Filename", "")
                    data_bytes = raw_body
                res = save_beam_file(fname, data_bytes)
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e), "reply": "File beam failed."}))
            return
        if ln > MAX_BEAM_BYTES:
            self._send(413, json.dumps({"ok": False, "error": "Payload too large"}))
            return
        body = self.rfile.read(ln) if ln > 0 else b""
        if p.path == "/cmd":
            try:
                j = json.loads(body.decode("utf-8"))
                rep = execute_cmd(j.get("cmd", ""))
                self._send(200, json.dumps({"ok": True, "reply": rep}))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/macro":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = run_macro(j.get("mode", ""))
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e), "reply": "Invalid macro payload."}))
        elif p.path == "/config/ai_key":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
                return
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = save_ai_config_key(j.get("provider", ""), j.get("api_key", ""))
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e), "reply": "Invalid config payload."}))
        elif p.path == "/autostart":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = set_autostart(bool(j.get("enabled", False)))
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/tasks":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = handle_tasks_action(j)
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/memory":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = handle_memory_action(j)
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/phone_status":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = update_phone_status(j)
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/phone_call":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = update_phone_call(j)
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/phone_notif":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
                return
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = update_phone_notif(j)
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/tts":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
                return
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                text = j.get("text", "")
                voice = validate_edge_tts_voice(j.get("voice", EDGE_TTS_DEFAULT_VOICE))
                mp3_bytes, err, hit = synthesize_edge_tts_mp3(text, voice)
                if mp3_bytes:
                    self.send_response(200)
                    self.send_header("Content-Type", "audio/mpeg")
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.send_header("X-TTS-Cache", "HIT" if hit else "MISS")
                    self.send_header("X-TTS-Voice", voice)
                    self.send_header("Content-Length", str(len(mp3_bytes)))
                    self.end_headers()
                    self.wfile.write(mp3_bytes)
                else:
                    self._send(503, json.dumps({"ok": False, "error": err or "edge-tts unavailable"}))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/backup":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
                return
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = save_phone_backup(j)
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/chess/review":
            if not _is_local_or_lan(self.client_address[0]):
                self._send(403, json.dumps({"ok": False, "error": "Local/LAN only"}))
                return
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = review_chess_game(j)
                self._send(200 if res.get("ok") else 400, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif p.path == "/clipboard":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = set_clipboard(j.get("text", ""))
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e), "reply": "Invalid clipboard payload."}))
        elif p.path == "/open_url":
            try:
                j = json.loads(body.decode("utf-8") or "{}")
                res = safe_open_url(j.get("url", ""))
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e), "reply": "Invalid URL payload."}))
        elif p.path == "/screen_vision":
            try:
                j = json.loads(body.decode("utf-8") or "{}") if body else {}
                res = analyze_screen_vision(j.get("prompt", ""))
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e), "reply": f"Screen vision error: {e}"}))
        elif p.path == "/update":
            try:
                res = smart_update_hud()
                self._send(200, json.dumps(res))
            except Exception as e:
                self._send(500, json.dumps({"ok": False, "reply": str(e)}))
        elif p.path == "/sfx/custom":
            try:
                os.makedirs(CACHE_DIR, exist_ok=True)
                with open(SFX_CACHE, "wb") as f:
                    f.write(body)
                self._send(200, json.dumps({"ok": True, "size": len(body)}))
            except Exception as e:
                self._send(500, json.dumps({"ok": False, "error": str(e)}))
        else:
            self._send(404, json.dumps({"error": "not found"}))


def start_floating_orb():
    """Cinema-grade frameless always-on-top Floating Golden IGRIS · ARISE Orb on Windows PC."""
    if not IS_WIN:
        return
    try:
        import math
        import random
        import tkinter as tk
    except Exception as e:
        print("Orb import error:", e)
        return
    try:
        root = tk.Tk()
        root.overrideredirect(True)
        root.attributes("-topmost", True)
        bg = "#010101"
        root.configure(bg=bg)
        try:
            root.attributes("-transparentcolor", bg)
        except Exception:
            pass
        W, H = 240, 268
        sw, sh = root.winfo_screenwidth(), root.winfo_screenheight()
        root.geometry(f"{W}x{H}+{sw - W - 24}+{sh - H - 64}")
        print("Floating Golden IGRIS Orb v6.4 active!")

        cv = tk.Canvas(root, width=W, height=H, bg=bg, highlightthickness=0, bd=0, cursor="hand2")
        cv.pack()

        st = {
            "t": 0.0,
            "pulse": 0.0,
            "seq": STATE.get("last_seq", 0),
            "msg_t": 0,
            "waves": [],
            "paused": False,
            "idle": 0,
            "hover": False,
            "dragging": False,
            "hidden": False,
            "auto_hide": True,
            "last_active": time.time(),
            "after_id": None,
        }

        def schedule(ms):
            if st["after_id"] is not None:
                try:
                    root.after_cancel(st["after_id"])
                except Exception:
                    pass
                st["after_id"] = None
            st["after_id"] = root.after(ms, tick)

        def wake(pulse_val=None):
            st["last_active"] = time.time()
            st["idle"] = 0
            if pulse_val is not None:
                st["pulse"] = max(st["pulse"], pulse_val)
                st["waves"].append([22.0, 1.0])
            if not st["hidden"] and not st["paused"]:
                schedule(0)

        drag = {"x": 0, "y": 0, "moved": False}
        def on_down(e):
            drag["x"], drag["y"], drag["moved"] = e.x_root - root.winfo_x(), e.y_root - root.winfo_y(), False
            st["dragging"] = True
            wake()
        def on_move(e):
            drag["moved"] = True
            st["last_active"] = time.time()
            st["idle"] = 0
            root.geometry(f"+{e.x_root - drag['x']}+{e.y_root - drag['y']}")
        def on_up(_e):
            st["dragging"] = False
            st["last_active"] = time.time()
            if not drag["moved"]:
                webbrowser.open(f"http://127.0.0.1:{PORT}/hud")
            wake()
        cv.bind("<ButtonPress-1>", on_down)
        cv.bind("<B1-Motion>", on_move)
        cv.bind("<ButtonRelease-1>", on_up)
        cv.bind("<Enter>", lambda _e: (st.__setitem__("hover", True), wake()))
        cv.bind("<Leave>", lambda _e: (st.__setitem__("hover", False), st.__setitem__("last_active", time.time())))

        eco_var = tk.BooleanVar(value=True)
        def toggle_eco():
            st["auto_hide"] = bool(eco_var.get())
            if not st["auto_hide"] and st["hidden"]:
                st["hidden"] = False
                root.deiconify()
            wake()
        def toggle_pause():
            st["paused"] = not st["paused"]
            if not st["paused"]:
                wake()

        bg_mic_var = tk.BooleanVar(value=False)
        def on_bg_mic_state(active, _msg):
            try:
                root.after(0, lambda: bg_mic_var.set(bool(active)))
            except Exception:
                pass
        def toggle_bg_mic():
            if bg_mic_var.get():
                start_bg_mic(on_state=on_bg_mic_state)
            else:
                stop_bg_mic()
            wake()

        autostart_var = tk.BooleanVar(value=is_autostart_enabled())
        def toggle_autostart():
            res = set_autostart(bool(autostart_var.get()))
            autostart_var.set(bool(res.get("enabled", False)))

        menu = tk.Menu(root, tearoff=0)
        menu.add_command(label="Open IGRIS HUD", command=lambda: webbrowser.open(f"http://127.0.0.1:{PORT}/hud"))
        menu.add_command(label="Open System Mode", command=open_system_mode)
        menu.add_command(label="Trigger Pulse", command=lambda: wake(1.8))
        menu.add_checkbutton(label="Start with Windows", variable=autostart_var, command=toggle_autostart)
        menu.add_checkbutton(label="Video Eco Mode (Auto-Hide)", variable=eco_var, command=toggle_eco)
        menu.add_checkbutton(label="Background Wake Word (Mic)", variable=bg_mic_var, command=toggle_bg_mic)
        menu.add_command(label="Pause / Resume Orb", command=toggle_pause)
        menu.add_command(label="Hide Floating Orb", command=lambda: (stop_bg_mic(), root.destroy()))
        cv.bind("<Button-3>", lambda e: menu.tk_popup(e.x_root, e.y_root))

        def is_fullscreen_active():
            try:
                import ctypes
                from ctypes import wintypes
                user32 = ctypes.windll.user32
                hwnd = user32.GetForegroundWindow()
                if not hwnd or hwnd == root.winfo_id():
                    return False
                if hwnd in (user32.GetDesktopWindow(), user32.GetShellWindow()):
                    return False
                cls_buf = ctypes.create_unicode_buffer(64)
                if user32.GetClassNameW(hwnd, cls_buf, 64) > 0:
                    if cls_buf.value in ("Progman", "WorkerW", "Shell_TrayWnd", "Shell_SecondaryTrayWnd"):
                        return False
                rect = wintypes.RECT()
                if not user32.GetWindowRect(hwnd, ctypes.byref(rect)):
                    return False
                return rect.left <= 0 and rect.top <= 0 and (rect.right - rect.left) >= sw and (rect.bottom - rect.top) >= sh
            except Exception:
                return False

        # 26-node ultra-light 3D geodesic mesh sphere (zero video lag!)
        N = 26
        phi = math.pi * (3 - math.sqrt(5))
        pts3 = []
        for i in range(N):
            y = 1.0 - (i / (N - 1)) * 2.0
            r = math.sqrt(max(0.0, 1.0 - y * y))
            th = phi * i
            pts3.append((math.cos(th) * r, y, math.sin(th) * r, i * 0.41))
        links = []
        for i in range(N):
            for j in range(i + 1, N):
                dx = pts3[i][0] - pts3[j][0]
                dy = pts3[i][1] - pts3[j][1]
                dz = pts3[i][2] - pts3[j][2]
                if math.sqrt(dx * dx + dy * dy + dz * dz) < 0.94:
                    links.append((i, j))

        # 18 orbiting golden plasma embers
        embers = [
            [random.uniform(0, math.pi * 2), random.uniform(1.06, 1.48), random.uniform(0.02, 0.06) * (1 if k % 2 else -1), random.uniform(0.55, 0.95)]
            for k in range(8)
        ]

        def tick():
            st["after_id"] = None
            now = time.time()
            cur_seq = STATE.get("last_seq", 0)
            if cur_seq != st["seq"]:
                st["seq"] = cur_seq
                st["pulse"] = 1.8
                st["msg_t"] = 90
                st["idle"] = 0
                st["last_active"] = now
                st["waves"].append([22.0, 1.0])
            if st["auto_hide"] and is_fullscreen_active():
                STATE["eco_fullscreen"] = True
                if not st["hidden"]:
                    st["hidden"] = True
                    root.withdraw()
                schedule(600)
                return
            elif st["hidden"]:
                STATE["eco_fullscreen"] = False
                st["hidden"] = False
                root.deiconify()
                st["idle"] = 0
                st["last_active"] = now
            else:
                STATE["eco_fullscreen"] = False
            is_idle_frozen = (
                not st["hover"]
                and not st["dragging"]
                and st["pulse"] <= 0.12
                and not st["waves"]
                and st["msg_t"] <= 0
                and (now - st["last_active"]) >= 5.0
            )
            if st["paused"] or is_idle_frozen:
                schedule(600)
                return
            st["idle"] += 1
            st["pulse"] *= 0.92
            if st["msg_t"] > 0:
                st["msg_t"] -= 1
            st["t"] += 0.048 + st["pulse"] * 0.06
            t = st["t"]
            p = st["pulse"]
            cx, cy = W / 2, 112
            R = 68 * (1.0 + p * 0.13 + math.sin(t * 2.2) * 0.028)

            cv.delete("all")

            # 1. Soft concentric outer golden halo rings
            for k, col in ((1.42, "#2b1c05"), (1.30, "#4d3209"), (1.16, "#8c5c10")):
                rk = R * k
                cv.create_oval(cx - rk, cy - rk, cx + rk, cy + rk, outline=col, width=1)

            # 2. Counter-rotating cardinal bracket arcs (Stark targeting look)
            for k in range(4):
                a0 = math.degrees(t * 0.35) + k * 90
                rk = R * 1.32
                cv.create_arc(cx - rk, cy - rk, cx + rk, cy + rk, start=a0, extent=38, style="arc", outline="#ffe699" if p > 0.2 else "#f5b942", width=2)
                rk2 = R * 1.12
                cv.create_arc(cx - rk2, cy - rk2, cx + rk2, cy + rk2, start=-a0 * 1.2 + 20, extent=28, style="arc", outline="#ffd257", width=1.4)

            # 3. 60-tick precision vernier compass dial
            for i in range(24):
                a = (i / 60.0) * math.pi * 2 + t * 0.11
                maj = (i % 3 == 0)
                ln = 10 if maj else 4.5
                r1, r2 = R * 1.18, R * 1.18 + ln
                cv.create_line(
                    cx + math.cos(a) * r1, cy + math.sin(a) * r1,
                    cx + math.cos(a) * r2, cy + math.sin(a) * r2,
                    fill="#fff0bd" if (maj and p > 0.2) else ("#ffd257" if maj else "#9c6b19"), width=1.5 if maj else 1
                )

            # 4. Expanding shockwave rings on command/pulse
            new_w = []
            for wr, wa in st["waves"]:
                wr += 4.2
                wa *= 0.92
                if wa > 0.08 and wr < 114:
                    col = "#fff2bf" if wa > 0.5 else ("#f5b942" if wa > 0.25 else "#7a5211")
                    cv.create_oval(cx - wr, cy - wr, cx + wr, cy + wr, outline=col, width=2 if wa > 0.4 else 1)
                    new_w.append([wr, wa])
            st["waves"] = new_w

            # 5. Orbiting golden embers
            for em in embers:
                em[0] += em[2] * (1.0 + p * 2.2)
                ex = cx + math.cos(em[0]) * R * em[1]
                ey = cy + math.sin(em[0]) * R * em[1] * em[3]
                sz = 1.6 + (0.8 if p > 0.3 else 0)
                cv.create_oval(ex - sz, ey - sz, ex + sz, ey + sz, fill="#ffe9a6", outline="")

            # 6. Project 3D 42-node geodesic mesh sphere
            ay, ax = t * 0.62, math.sin(t * 0.36) * 0.45
            cay, say = math.cos(ay), math.sin(ay)
            cax, sax = math.cos(ax), math.sin(ax)
            proj = []
            for x, y, z, ph in pts3:
                x1 = x * cay + z * say
                z1 = -x * say + z * cay
                y2 = y * cax - z1 * sax
                z2 = y * sax + z1 * cax
                sc = 210.0 / (210.0 - z2 * R)
                proj.append((cx + x1 * R * sc, cy + y2 * R * sc, z2, ph))

            # Razor-thin depth-shaded golden lattice
            for i, j in links:
                a, b = proj[i], proj[j]
                zm = (a[2] + b[2]) * 0.5
                wv = 0.5 + 0.5 * math.sin(t * 3.0 - a[3])
                if zm > 0.35 or p > 0.4:
                    col = "#fff2bf" if wv > 0.8 else "#ffd257"
                    lw = 1.25
                elif zm > -0.2:
                    col = "#d99a2b"
                    lw = 1
                else:
                    col = "#5e3e0c"
                    lw = 1
                cv.create_line(a[0], a[1], b[0], b[1], fill=col, width=lw)

            # Star-like glowing vertex nodes
            for px, py, pz, ph in proj:
                tw = 0.78 + 0.22 * math.sin(t * 4.5 + ph * 2.0)
                rad = (1.5 + (pz + 1.0) * 1.05 + p * 0.8) * tw
                col = "#ffffff" if pz > 0.38 else ("#ffe699" if pz > -0.05 else "#b87a1c")
                cv.create_oval(px - rad, py - rad, px + rad, py + rad, fill=col, outline="")

            # 7. Triple nested counter-rotating golden hexagons + white diamond heart
            for fr, sp, col, lw in ((0.46, -0.95, "#f5b942", 1.6), (0.33, 1.35, "#ffe699", 2.0), (0.20, -2.0, "#ffffff", 2.2)):
                hpts = []
                ang0 = t * sp
                for s in range(6):
                    a = ang0 + (s / 6.0) * math.pi * 2
                    hpts.extend([cx + math.cos(a) * R * fr, cy + math.sin(a) * R * fr])
                cv.create_polygon(hpts, outline=col, fill="", width=lw)
            dr = R * (0.095 + p * 0.04)
            cv.create_polygon(cx, cy - dr, cx + dr, cy, cx, cy + dr, cx - dr, cy, fill="#ffffff", outline="#ffe699", width=1)

            # 8. Sleek bottom pill: live reply on command OR live CPU/RAM mini telemetry
            cv.create_text(cx, 214, text="IGRIS · ARISE", fill="#ffe699", font=("Segoe UI", 9, "bold"))
            call_active = bool(PHONE_CALL_STATE.get("active", False)) and (time.time() - float(PHONE_CALL_STATE.get("ts") or 0)) < 90
            notif_recent = bool(LAST_NOTIF.get("label")) and (time.time() - float(LAST_NOTIF.get("ts") or 0)) < 12
            if call_active:
                sub = str(PHONE_CALL_STATE.get("label") or "📞 Incoming call")[:30]
                scol = "#ff6b6b" if PHONE_CALL_STATE.get("is_spam") else "#7dffb3"
                st["pulse"] = max(st["pulse"], 0.65)
                st["idle"] = 0
                st["last_active"] = now
            elif notif_recent:
                sub = str(LAST_NOTIF.get("label") or "💬 WhatsApp")[:30]
                scol = "#7dd3fc"
                st["pulse"] = max(st["pulse"], 0.38)
                st["idle"] = 0
                st["last_active"] = now
            elif st["msg_t"] > 0:
                sub = str(STATE.get("last_reply", "Done, boss."))[:28]
                scol = "#fff2bf"
            else:
                linked = (time.time() - STATE.get("last_ping", 0.0)) < 90
                dot = "● LINKED  ·  " if linked else ""
                sub = f"{dot}CPU {STATE.get('cpu', 0)}%  ·  RAM {STATE.get('ram', 0)}%"
                scol = "#7dffb3" if linked else "#d9a23b"
            cv.create_text(cx, 232, text=sub, fill=scol, font=("Segoe UI", 7, "bold"))
            cv.create_text(cx, 248, text="CLICK TO OPEN HUD", fill="#8c6724", font=("Segoe UI", 6, "bold"))
            # Adaptive Eco FPS: fast during pulse (38ms), chill while active (70-105ms), 0 FPS when idle >= 5s
            schedule(38 if (st["pulse"] > 0.12 or st["waves"]) else (70 if st["idle"] < 80 else 105))

        tick()
        root.mainloop()
    except Exception as e:
        print("Orb error:", e)

def udp_discovery_loop():
    """Zero-config LAN auto-discovery so the Igris phone app ALWAYS finds PC even when DHCP IP changes."""
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("0.0.0.0", 8766))
        while True:
            try:
                data, addr = sock.recvfrom(256)
                if b"IGRIS_DISCOVER" in data:
                    sock.sendto(f"IGRIS_PC:{PORT}:{platform.node()}:{VERSION}".encode("utf-8"), addr)
            except Exception:
                pass
    except Exception as e:
        print("UDP discovery note:", e)


def _already_running():
    try:
        r = urllib.request.urlopen(f"http://127.0.0.1:{PORT}/status", timeout=0.6)
        return r.status == 200
    except Exception:
        return False


def main():
    if _already_running():
        print(f"IGRIS PC already running on port {PORT} — opening HUD instead of duplicate!")
        webbrowser.open(f"http://127.0.0.1:{PORT}/hud")
        return
    ip = local_ip()
    print(f"IGRIS PC v6.7 (Ultra-Light Zero-Lag Floating Orb): http://127.0.0.1:{PORT}/hud | Network: http://{ip}:{PORT}/hud")
    threading.Thread(target=stats_loop, daemon=True).start()
    threading.Thread(target=udp_discovery_loop, daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    threading.Thread(target=lambda: (time.sleep(0.8), webbrowser.open(f"http://127.0.0.1:{PORT}/hud")), daemon=True).start()
    if IS_WIN:
        # Run HTTP server + global hotkey listener in daemon threads so Tkinter Floating Orb owns the MAIN thread
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        threading.Thread(target=start_global_hotkey_listener, daemon=True).start()
        threading.Thread(target=lambda: (time.sleep(1.0), speak_win("IGRIS online, boss.")), daemon=True).start()
        try:
            start_floating_orb()
        except Exception as e:
            print("Floating orb error:", e)
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
