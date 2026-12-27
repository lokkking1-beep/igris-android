#!/usr/bin/env python3
"""IGRIS PC v5.0 — Stark Expo 2026 Hyper-Engine Edition (Portable Zero-Install)."""
import datetime
import hashlib
import json
import re
import os
import platform
import shutil
import socket
import sys
import subprocess
import threading
import time
import urllib.parse
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    import psutil
except ImportError:
    psutil = None

PORT = 8765
VERSION = 'v5.2'
RAW_PY_URL = 'https://raw.githubusercontent.com/lokkking1-beep/igris-android/main/pc/igris_pc.py'
CACHE_DIR = os.path.join(os.getenv('LOCALAPPDATA') or os.path.expanduser('~'), 'IGRIS')
HUD_CACHE = os.path.join(CACHE_DIR, 'hud_cache.html')
VER_CACHE = os.path.join(CACHE_DIR, 'hud_version.txt')
SFX_CACHE = os.path.join(CACHE_DIR, 'hud_sfx.mp3')
DOWNLOADS = os.path.join(os.path.expanduser("~"), "Downloads")
IS_WIN = platform.system() == "Windows"
START_TS = time.time()

STATE = {
    "cpu": 0,
    "ram": 0,
    "disk_gb": 0.0,
    "bat": 100,
    "net_kb": 0.0,
    "last_cmd": "v5.0 boot",
    "last_reply": "Stark Expo Hyper-Engine online",
    "theme": "cyan",
    "host": platform.node(),
}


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
        time.sleep(2.5)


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


def press_vk(code_hex):
    if not IS_WIN:
        return
    try:
        ps = (
            f"$sig='[DllImport(\"user32.dll\")] public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);';"
            f"$t=Add-Type -MemberDefinition $sig -Name 'K' -Namespace 'W' -PassThru;"
            f"$t::keybd_event({code_hex},0,0,[UIntPtr]::Zero);$t::keybd_event({code_hex},0,2,[UIntPtr]::Zero)"
        )
        subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
    except Exception:
        pass


def execute_cmd(raw):
    cmd = (raw or "").strip()
    lc = cmd.lower()
    STATE["last_cmd"] = cmd
    if lc in ("theme cyan", "cyan", "stark"):
        STATE["theme"] = "cyan"; rep = "Theme -> STARK CYAN"
    elif lc in ("theme gold", "gold"):
        STATE["theme"] = "gold"; rep = "Theme -> MARK-85 GOLD"
    elif lc in ("theme red", "red"):
        STATE["theme"] = "red"; rep = "Theme -> HULKBUSTER RED"
    elif lc in ("theme green", "green"):
        STATE["theme"] = "green"; rep = "Theme -> STEALTH GREEN"
    elif "clean" in lc:
        rep = clean_downloads()
    elif "coding" in lc:
        try:
            subprocess.Popen(["code"], shell=IS_WIN)
        except Exception:
            pass
        webbrowser.open("https://github.com")
        rep = "Coding Mode launched"
    elif "movie" in lc:
        webbrowser.open("https://www.youtube.com")
        rep = "Movie Mode launched"
    elif "gaming" in lc:
        STATE["theme"] = "red"; rep = "Gaming Boost Mode active"
    elif "chrome" in lc:
        webbrowser.open("https://www.google.com"); rep = "Browser opened"
    elif "youtube" in lc:
        webbrowser.open("https://www.youtube.com"); rep = "YouTube opened"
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
    elif "lock" in lc:
        if IS_WIN:
            subprocess.Popen(["rundll32.exe", "user32.dll,LockWorkStation"])
        rep = "Workstation locked"
    elif "vol up" in lc:
        press_vk("0xAF"); press_vk("0xAF"); rep = "Volume up"
    elif "vol down" in lc:
        press_vk("0xAE"); press_vk("0xAE"); rep = "Volume down"
    elif "play" in lc or "pause" in lc or "media" in lc:
        press_vk("0xB3"); rep = "Media toggled"
    elif "scroll" in lc:
        press_vk("0x22"); rep = "Scrolled down"
    elif "shot" in lc or "screenshot" in lc:
        press_vk("0x2C"); rep = "Screenshot captured"
    elif lc.startswith("type "):
        txt = cmd[5:].replace("'", "''")
        if IS_WIN and txt:
            ps = f"Add-Type -AssemblyName System.Windows.Forms;[System.Windows.Forms.SendKeys]::SendWait('{txt}')"
            subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
        rep = f"Typed: {cmd[5:]}"
    else:
        rep = f"Executed: {cmd}"
    STATE["last_reply"] = rep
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
        <button class="btn" id="sfxB">🔇 SFX</button>
        <button class="btn" id="mp3B" title="Load your HUD MP3 once">🎵 MP3</button>
        <button class="btn" id="voiB">🔊 Voice</button>
        <button class="btn" id="odB">⚡ Overdrive</button>
        <button class="btn" id="updB">↻ Update</button>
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
  let pingTm=null,custAud=null,hasMp3=false;
  function checkMp3(){fetch("/sfx/custom",{method:"HEAD"}).then(r=>{hasMp3=r.ok;if(hasMp3){$("mp3B").textContent="🎵 MP3 ✓";$("mp3B").classList.add("act");}}).catch(()=>{});}
  checkMp3();
  function initA(){
    if(!ac){ac=new(window.AudioContext||window.webkitAudioContext)();const l=ac.sampleRate*1.2;nbuf=ac.createBuffer(1,l,ac.sampleRate);const d=nbuf.getChannelData(0);for(let i=0;i<l;i++)d[i]=Math.random()*2-1;}
    if(ac.state==="suspended")ac.resume().catch(()=>{});
    if(!humS){
      humS=ac.createOscillator();const o2=ac.createOscillator(),o3=ac.createOscillator(),f=ac.createBiquadFilter();
      humG=ac.createGain();
      humS.type="sine";humS.frequency.value=41.2;
      o2.type="sawtooth";o2.frequency.value=82.4;
      o3.type="triangle";o3.frequency.value=123.5;
      f.type="lowpass";f.frequency.value=190;f.Q.value=4.5;
      humG.gain.value=0;
      humS.connect(humG);o2.connect(f);o3.connect(f);f.connect(humG);humG.connect(ac.destination);
      humS.start();o2.start();o3.start();
    }
    humG.gain.setTargetAtTime(sfx&&!hasMp3?(od?.085:.038):0,ac.currentTime,.18);
    if(sfx&&!hasMp3&&!pingTm){
      pingTm=setInterval(()=>{
        if(!sfx||hasMp3)return;
        if(Math.random()<.65)sonarPing();
        else dataTicks(3+Math.floor(Math.random()*4));
      },3400);
    }
  }
  function stopAmb(){
    if(pingTm){clearInterval(pingTm);pingTm=null;}
    if(humG&&ac)humG.gain.setTargetAtTime(0,ac.currentTime,.12);
    if(custAud){try{custAud.pause();}catch(e){}}
  }
  function uiChirp(freq=1480){
    if(!sfx)return;initA();const n=ac.currentTime,o=ac.createOscillator(),g=ac.createGain();
    o.type="sine";o.frequency.setValueAtTime(freq,n);o.frequency.exponentialRampToValueAtTime(freq*1.45,n+.045);
    g.gain.setValueAtTime(.045,n);g.gain.exponentialRampToValueAtTime(.001,n+.09);
    o.connect(g);g.connect(ac.destination);o.start(n);o.stop(n+.1);
  }
  function sonarPing(){
    if(!sfx||!ac)return;const n=ac.currentTime,o=ac.createOscillator(),g=ac.createGain();
    o.type="sine";o.frequency.setValueAtTime(1046,n);o.frequency.exponentialRampToValueAtTime(880,n+.45);
    g.gain.setValueAtTime(.001,n);g.gain.linearRampToValueAtTime(.032,n+.015);g.gain.exponentialRampToValueAtTime(.0008,n+.7);
    o.connect(g);g.connect(ac.destination);o.start(n);o.stop(n+.72);
  }
  function dataTicks(cnt=5){
    if(!sfx||!ac)return;const n=ac.currentTime;
    for(let i=0;i<cnt;i++){
      const t=n+i*.055,o=ac.createOscillator(),g=ac.createGain();
      o.type="triangle";o.frequency.setValueAtTime(1600+Math.random()*1400,t);
      g.gain.setValueAtTime(.026,t);g.gain.exponentialRampToValueAtTime(.001,t+.032);
      o.connect(g);g.connect(ac.destination);o.start(t);o.stop(t+.035);
    }
  }
  function playRiserDrop(){
    if(!sfx)return;initA();const n=ac.currentTime;
    if(nbuf){
      const s=ac.createBufferSource();s.buffer=nbuf;
      const bp=ac.createBiquadFilter();bp.type="bandpass";bp.Q.value=6;
      bp.frequency.setValueAtTime(320,n);bp.frequency.exponentialRampToValueAtTime(4800,n+.58);
      const g=ac.createGain();g.gain.setValueAtTime(.001,n);g.gain.linearRampToValueAtTime(.14,n+.48);g.gain.exponentialRampToValueAtTime(.001,n+.68);
      s.connect(bp);bp.connect(g);g.connect(ac.destination);s.start(n);s.stop(n+.7);
    }
    const r=ac.createOscillator(),rg=ac.createGain();
    r.type="sawtooth";r.frequency.setValueAtTime(95,n);r.frequency.exponentialRampToValueAtTime(520,n+.55);
    rg.gain.setValueAtTime(.001,n);rg.gain.linearRampToValueAtTime(.06,n+.5);rg.gain.exponentialRampToValueAtTime(.001,n+.62);
    r.connect(rg);rg.connect(ac.destination);r.start(n);r.stop(n+.65);
    const sub=ac.createOscillator(),sg=ac.createGain();
    sub.type="sine";sub.frequency.setValueAtTime(135,n+.52);sub.frequency.exponentialRampToValueAtTime(30,n+1.25);
    sg.gain.setValueAtTime(.001,n+.5);sg.gain.linearRampToValueAtTime(.28,n+.54);sg.gain.exponentialRampToValueAtTime(.001,n+1.3);
    sub.connect(sg);sg.connect(ac.destination);sub.start(n+.5);sub.stop(n+1.32);
  }
  function playConnChime(){
    if(!sfx||!ac)return;const n=ac.currentTime;
    [523.25,659.25,783.99,1046.5].forEach((fr,i)=>{
      const t=n+i*.06,o=ac.createOscillator(),g=ac.createGain();
      o.type="sine";o.frequency.value=fr;
      g.gain.setValueAtTime(.001,t);g.gain.linearRampToValueAtTime(.05,t+.02);g.gain.exponentialRampToValueAtTime(.001,t+.55);
      o.connect(g);g.connect(ac.destination);o.start(t);o.stop(t+.58);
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
  async function poll(){
    try{
      const s=await(await fetch("/status")).json();
      $("cpuV").textContent=s.cpu+"%";$("cpuR").setAttribute("stroke-dashoffset",String(194.8*(1-s.cpu/100)));
      $("ramV").textContent=s.ram+"%";$("ramR").setAttribute("stroke-dashoffset",String(219.9*(1-s.ram/100)));
      $("batV").textContent=s.bat+"%";$("batR").setAttribute("stroke-dashoffset",String(182.2*(1-s.bat/100)));
      $("dskV").textContent=s.disk_gb+" GB";$("hst").textContent=s.host;$("netV").textContent=s.net_kb+" KB/s";
      if(s.theme&&s.theme!==cur)setTh(s.theme);
      nh.shift();nh.push(s.net_kb);
      ng.clearRect(0,0,220,44);const pk=Math.max(...nh,20);ng.strokeStyle=TH[cur].c;ng.lineWidth=1.6;ng.beginPath();nh.forEach((v,i)=>{const x=i/31*220,y=40-(v/pk)*34;i?ng.lineTo(x,y):ng.moveTo(x,y);});ng.stroke();
    }catch(e){}
    try{const fl=await(await fetch("/files")).json();$("fc").textContent=fl.length;$("fl").innerHTML=fl.map(f=>`<li class="fi"><span class="fn">${f.name}</span><span style="color:var(--mut)">${f.size}</span></li>`).join("");}catch(e){}
  }
  setInterval(()=>{const d=new Date();$("clk").textContent=d.toTimeString().slice(0,8);const u=Math.floor((Date.now()-t0)/1000);$("upt").textContent=String(Math.floor(u/3600)).padStart(2,"0")+":"+String(Math.floor(u%3600/60)).padStart(2,"0")+":"+String(u%60).padStart(2,"0");},1000);
  setInterval(poll,2200);poll();
  // Live Open-Meteo weather (Pune)
  fetch("https://api.open-meteo.com/v1/forecast?latitude=18.5204&longitude=73.8567&current=temperature_2m,relative_humidity_2m,wind_speed_10m&daily=temperature_2m_max,temperature_2m_min&timezone=Asia%2FKolkata").then(r=>r.json()).then(j=>{if(j.current){$("wTmp").textContent=Math.round(j.current.temperature_2m)+"°C";$("wMeta").innerHTML="Humidity: "+j.current.relative_humidity_2m+"%<br>Wind: "+j.current.wind_speed_10m+" km/h";$("wCnd").textContent="Live";}}).catch(()=>{});

  // 100x Hyper-Engine Animation Canvas
  const cv=$("cv"),ctx=cv.getContext("2d"); let w=0,h=0,r1=0,r2=0,r3=0,sw=[],sp=[],pts=[];
  for(let i=0;i<220;i++)pts.push({a:Math.random()*Math.PI*2,r:.4+Math.random()*1.45,s:(.002+Math.random()*.01)*(Math.random()>.2?1:-1),z:Math.random(),sz:.7+Math.random()*2.1});
  function rsz(){const d=Math.min(devicePixelRatio||1,2);w=innerWidth;h=innerHeight;cv.width=w*d;cv.height=h*d;ctx.setTransform(d,0,0,d,0,0);}
  addEventListener("resize",rsz);rsz();
  addEventListener("mousemove",e=>{tx=(e.clientX/Math.max(1,w)-.5)*2;ty=(e.clientY/Math.max(1,h)-.5)*2;});
  function fire(p){pulse=Math.max(pulse,p);shake=Math.max(shake,p*6.5);sw.push({r:40,a:.95});for(let i=0;i<32;i++){const a=Math.random()*Math.PI*2,v=3+Math.random()*10;sp.push({x:w*.455,y:h*.49,vx:Math.cos(a)*v,vy:Math.sin(a)*v,l:1});}}
  cv.onclick=()=>{if(!sfx){sfx=true;$("sfxB").textContent="🔊 SFX";$("sfxB").classList.add("act");initA();}blade(true);fire(1.7);toast("⚡ HYPER PULSE FIRED");};

  let tm=0;
  function draw(){
    ctx.clearRect(0,0,w,h);
    mx+=(tx-mx)*.08;my+=(ty-my)*.08;pulse*=.92;shake*=.85;
    const baseSp=.011+(od?.045:0)+pulse*.04; tm+=baseSp; r1+=baseSp*.7; r2-=baseSp*1.35; r3+=baseSp*2.1;
    const cx=(w>1024?w*.455:w*.5)+mx*18+(Math.random()-.5)*shake;
    const cy=(w>1024?h*.49:185)+my*14+(Math.random()-.5)*shake;
    const R=Math.min(w,h)*(w>1024?.265:.25)*(1+pulse*.055), t=TH[cur], rgb=t.r;

    // 1. Perspective PCB circuit traces + racing data packets
    ctx.save();ctx.strokeStyle="rgba("+rgb+",.2)";ctx.lineWidth=1.4;
    const lines=[[[w*.06,h*.28],[w*.2,h*.28],[cx-R*.92,cy-R*.4]],[[w*.08,h*.55],[w*.22,h*.55],[cx-R*.96,cy+R*.25]],[[cx+R*.85,cy-R*.35],[w*.69,h*.27],[w*.8,h*.27]],[[cx+R*.9,cy+R*.22],[w*.67,h*.6],[w*.81,h*.6]]];
    lines.forEach((L,idx)=>{ctx.beginPath();ctx.moveTo(L[0][0],L[0][1]);ctx.lineTo(L[1][0],L[1][1]);ctx.lineTo(L[2][0],L[2][1]);ctx.stroke();const u=(tm*1.4+idx*.27)%1;const px=u<.5?L[0][0]+(L[1][0]-L[0][0])*u*2:L[1][0]+(L[2][0]-L[1][0])*(u-.5)*2;const py=u<.5?L[0][1]+(L[1][1]-L[0][1])*u*2:L[1][1]+(L[2][1]-L[1][1])*(u-.5)*2;ctx.fillStyle=t.h;ctx.beginPath();ctx.arc(px,py,2.8,0,Math.PI*2);ctx.fill();});
    ctx.restore();

    // 2. Volumetric Core Halo
    const hg=ctx.createRadialGradient(cx,cy,R*.04,cx,cy,R*2.05);
    hg.addColorStop(0,"rgba(255,255,255,.58)");hg.addColorStop(.2,"rgba("+rgb+",.42)");hg.addColorStop(.52,"rgba("+rgb+",.1)");hg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=hg;ctx.beginPath();ctx.arc(cx,cy,R*2.05,0,Math.PI*2);ctx.fill();

    // 3. Outer Audio-Reactive Radial Spectrum Bars
    ctx.save();ctx.translate(cx,cy);
    for(let i=0;i<84;i++){const a=i/84*Math.PI*2+r1*.2;const wv=Math.abs(Math.sin(tm*5+i*.5))*Math.abs(Math.cos(tm*2.3-i*.28));const len=4+wv*(od?48:24)+pulse*22;ctx.strokeStyle=i%7===0?t.h:"rgba("+rgb+","+(0.25+wv*.6)+")";ctx.lineWidth=i%7===0?2.4:1.2;ctx.beginPath();ctx.moveTo(Math.cos(a)*R*1.08,Math.sin(a)*R*1.08);ctx.lineTo(Math.cos(a)*(R*1.08+len),Math.sin(a)*(R*1.08+len));ctx.stroke();}
    ctx.restore();

    // 4. Radar Sweep Cone
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r1*1.1);const swg=ctx.createLinearGradient(0,0,R,0);swg.addColorStop(0,"rgba("+rgb+",.28)");swg.addColorStop(1,"rgba("+rgb+",0)");ctx.fillStyle=swg;ctx.beginPath();ctx.moveTo(0,0);ctx.arc(0,0,R*.96,-.32,0);ctx.closePath();ctx.fill();ctx.restore();

    // 5. Dual Signature Red Accent Arcs (Stark Expo 2010 vibe!)
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r2*.8);ctx.strokeStyle="#ff3838";ctx.shadowColor="#ff3838";ctx.shadowBlur=12;ctx.lineWidth=3.2;ctx.beginPath();ctx.arc(0,0,R*.94,Math.PI*1.02,Math.PI*1.58);ctx.stroke();ctx.beginPath();ctx.arc(0,0,R*.94,Math.PI*.12,Math.PI*.36);ctx.stroke();ctx.shadowBlur=0;ctx.restore();

    // 6. 12 Spinning Curved Turbine Blades
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r2*.75);
    for(let i=0;i<12;i++){ctx.save();ctx.rotate(i/12*Math.PI*2);const bg=ctx.createLinearGradient(R*.4,0,R*.86,0);bg.addColorStop(0,"rgba("+rgb+",.9)");bg.addColorStop(.55,t.c);bg.addColorStop(1,"rgba("+rgb+",.08)");ctx.fillStyle=bg;ctx.beginPath();ctx.moveTo(R*.4,-R*.035);ctx.quadraticCurveTo(R*.64,-R*.15,R*.86,-R*.04);ctx.lineTo(R*.83,R*.055);ctx.quadraticCurveTo(R*.62,-R*.02,R*.4,R*.045);ctx.closePath();ctx.fill();ctx.restore();}
    ctx.restore();

    // 7. True 3D Tilted Gimbal Gyroscope Ellipses
    ctx.save();ctx.translate(cx,cy);
    [{rx:R*.98,ry:R*(.24+Math.sin(r1)*.12),rot:r1*.7+mx*.3},{rx:R*.82,ry:R*(.3+Math.cos(r2)*.14),rot:r2*.6-my*.35}].forEach(g=>{ctx.save();ctx.rotate(g.rot);ctx.strokeStyle="rgba("+rgb+",.48)";ctx.lineWidth=1.8;ctx.setLineDash([24,10,5,10]);ctx.beginPath();ctx.ellipse(0,0,g.rx,Math.max(8,g.ry),0,0,Math.PI*2);ctx.stroke();ctx.restore();});
    ctx.restore();

    // 8. Thick Counter-Rotating Segmented Plasma Coils
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r1*1.15);
    for(let i=0;i<8;i++){ctx.strokeStyle=t.h;ctx.lineWidth=6;ctx.beginPath();ctx.arc(0,0,R*.72,i/8*Math.PI*2+.1,(i+1)/8*Math.PI*2-.1);ctx.stroke();}
    ctx.restore();

    // 9. High-RPM Aperture + Triangle Core
    ctx.save();ctx.translate(cx,cy);ctx.rotate(r3);
    ctx.strokeStyle=t.c;ctx.lineWidth=3.2;ctx.beginPath();
    for(let i=0;i<3;i++){const a=i/3*Math.PI*2-Math.PI/2;const px=Math.cos(a)*R*.27,py=Math.sin(a)*R*.27;i?ctx.lineTo(px,py):ctx.moveTo(px,py);}
    ctx.closePath();ctx.stroke();
    const cg=ctx.createRadialGradient(0,0,1,0,0,R*.24);cg.addColorStop(0,"#fff");cg.addColorStop(.45,t.h);cg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=cg;ctx.beginPath();ctx.arc(0,0,R*.24,0,Math.PI*2);ctx.fill();
    ctx.restore();

    // 10. Dual Horizontal Anamorphic Flares
    [-R*.28,0].forEach((dy,i)=>{const fw=R*(i?2.8:2.1)+pulse*80;const fg=ctx.createLinearGradient(cx-fw,cy+dy,cx+fw,cy+dy);fg.addColorStop(0,"rgba("+rgb+",0)");fg.addColorStop(.5,"rgba(255,255,255,"+(i?.38:.24)+")");fg.addColorStop(1,"rgba("+rgb+",0)");ctx.fillStyle=fg;ctx.fillRect(cx-fw,cy+dy-1.8,fw*2,3.6);});

    // 11. Plasma Lightning Arcs
    const acnt=od?5:(pulse>.3?3:1);
    if(Math.random()<(od?.9:.45+pulse*.5)){for(let k=0;k<acnt;k++){const a=Math.random()*Math.PI*2;ctx.strokeStyle=t.h;ctx.lineWidth=1.8;ctx.beginPath();ctx.moveTo(cx+Math.cos(a)*R*.2,cy+Math.sin(a)*R*.2);for(let s=1;s<7;s++){const fr=s/7;ctx.lineTo(cx+Math.cos(a)*R*(.2+.75*fr)+(Math.random()-.5)*24,cy+Math.sin(a)*R*(.2+.75*fr)+(Math.random()-.5)*24);}ctx.stroke();}}

    // 12. 220 Orbiting Plasma Particles
    pts.forEach(p=>{p.a+=p.s*(od?3.2:1.2);const pr=R*p.r*(1+pulse*.06);ctx.fillStyle=p.z>.7?t.h:"rgba("+rgb+",.5)";ctx.beginPath();ctx.arc(cx+Math.cos(p.a)*pr,cy+Math.sin(p.a)*pr*.88,p.sz*(od?1.25:1),0,Math.PI*2);ctx.fill();});

    // 13. Shockwaves & Hot Sparks
    for(let i=sw.length-1;i>=0;i--){sw[i].r+=18;sw[i].a*=.9;ctx.strokeStyle="rgba("+rgb+","+sw[i].a+")";ctx.lineWidth=3;ctx.beginPath();ctx.arc(cx,cy,sw[i].r,0,Math.PI*2);ctx.stroke();if(sw[i].a<.04)sw.splice(i,1);}
    for(let i=sp.length-1;i>=0;i--){const q=sp[i];ctx.strokeStyle="rgba("+rgb+","+q.l+")";ctx.lineWidth=2;ctx.beginPath();ctx.moveTo(q.x,q.y);q.x+=q.vx;q.y+=q.vy;q.vx*=.95;q.vy*=.95;q.l-=.025;ctx.lineTo(q.x,q.y);ctx.stroke();if(q.l<=0)sp.splice(i,1);}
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
        ln = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(ln) if ln > 0 else b""
        if p.path == "/cmd":
            try:
                j = json.loads(body.decode("utf-8"))
                rep = execute_cmd(j.get("cmd", ""))
                self._send(200, json.dumps({"ok": True, "reply": rep}))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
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


def main():
    ip = local_ip()
    print(f"IGRIS PC v5.2 (HUD SFX + Smart Update): http://127.0.0.1:{PORT}/hud | Network: http://{ip}:{PORT}/hud")
    threading.Thread(target=stats_loop, daemon=True).start()
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    threading.Thread(target=lambda: (time.sleep(0.8), webbrowser.open(f"http://127.0.0.1:{PORT}/hud")), daemon=True).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
