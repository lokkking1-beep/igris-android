#!/usr/bin/env python3
"""IGRIS PC v4.0 — Mark LXXXV Turbine & Stark Expo HUD (Zero-Install Portable Bridge)."""
import datetime
import json
import os
import platform
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.parse
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

try:
    import psutil
except ImportError:
    psutil = None

PORT = 8765
DOWNLOADS = os.path.join(os.path.expanduser("~"), "Downloads")
DESKTOP = os.path.join(os.path.expanduser("~"), "Desktop")
LAST_CMD = "v4.0 boot"
LAST_REPLY = "Mark LXXXV Shadow Turbine online"
CURRENT_THEME = "gold"
IS_WIN = platform.system() == "Windows"


def local_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"


def sys_stats():
    cpu, ram, disk_gb, bat = 0, 0, 0.0, 100
    if psutil:
        try:
            cpu = int(psutil.cpu_percent(interval=None))
        except Exception:
            pass
        try:
            ram = int(psutil.virtual_memory().percent)
        except Exception:
            pass
        try:
            root = "C:\\" if IS_WIN else "/"
            disk_gb = round(psutil.disk_usage(root).free / (1024 ** 3), 1)
        except Exception:
            pass
        try:
            b = psutil.sensors_battery()
            bat = int(b.percent) if b else 100
        except Exception:
            pass
    return {
        "cpu": cpu,
        "ram": ram,
        "disk_gb": disk_gb,
        "bat": bat,
        "host": platform.node(),
        "theme": CURRENT_THEME,
        "last_cmd": LAST_CMD,
        "last_reply": LAST_REPLY,
        "time": datetime.datetime.now().strftime("%H:%M:%S"),
    }


def list_downloads():
    items = []
    try:
        if os.path.isdir(DOWNLOADS):
            for name in sorted(
                os.listdir(DOWNLOADS),
                key=lambda n: os.path.getmtime(os.path.join(DOWNLOADS, n)),
                reverse=True,
            )[:18]:
                fp = os.path.join(DOWNLOADS, name)
                if os.path.isfile(fp):
                    sz = os.path.getsize(fp)
                    sz_str = f"{sz/1048576:.1f} MB" if sz >= 1048576 else f"{max(1, sz//1024)} KB"
                    items.append({"name": name, "size": sz_str})
    except Exception:
        pass
    return items


def clean_downloads():
    if not os.path.isdir(DOWNLOADS):
        return "Downloads folder not found"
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
        dest_folder = next((k for k, exts in groups.items() if ext in exts), None)
        if not dest_folder:
            continue
        dpath = os.path.join(DOWNLOADS, dest_folder)
        os.makedirs(dpath, exist_ok=True)
        try:
            shutil.move(src, os.path.join(dpath, name))
            moved += 1
        except Exception:
            pass
    return f"Sorted {moved} file(s) in Downloads"


def press_vk(code_hex):
    if not IS_WIN:
        return
    try:
        ps = (
            f"$ws=New-Object -ComObject WScript.Shell; "
            f"$sig='[DllImport(\"user32.dll\")] public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);'; "
            f"$t=Add-Type -MemberDefinition $sig -Name 'K' -Namespace 'W' -PassThru; "
            f"$t::keybd_event({code_hex},0,0,[UIntPtr]::Zero); $t::keybd_event({code_hex},0,2,[UIntPtr]::Zero)"
        )
        subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
    except Exception:
        pass


def execute_cmd(raw):
    global LAST_CMD, LAST_REPLY, CURRENT_THEME
    cmd = (raw or "").strip()
    lc = cmd.lower()
    LAST_CMD = cmd

    if lc in ("theme gold", "gold"):
        CURRENT_THEME = "gold"
        reply = "HUD Theme -> GOLD (Mark LXXXV)"
    elif lc in ("theme cyan", "cyan", "stark"):
        CURRENT_THEME = "cyan"
        reply = "HUD Theme -> CYAN (Stark Expo)"
    elif lc in ("theme red", "red"):
        CURRENT_THEME = "red"
        reply = "HUD Theme -> RED (Hulkbuster)"
    elif lc in ("theme green", "green"):
        CURRENT_THEME = "green"
        reply = "HUD Theme -> GREEN (Stealth Grid)"
    elif "clean" in lc:
        reply = clean_downloads()
    elif "coding" in lc:
        CURRENT_THEME = "cyan"
        try:
            subprocess.Popen(["code"], shell=IS_WIN)
        except Exception:
            pass
        webbrowser.open("https://github.com")
        reply = "Coding Mode: VS Code + GitHub launched"
    elif "movie" in lc:
        CURRENT_THEME = "gold"
        webbrowser.open("https://www.youtube.com")
        reply = "Movie Mode: YouTube launched"
    elif "gaming" in lc:
        CURRENT_THEME = "red"
        reply = "Gaming Mode active (Performance Theme)"
    elif "chrome" in lc:
        webbrowser.open("https://www.google.com")
        reply = "Opened browser"
    elif "youtube" in lc:
        webbrowser.open("https://www.youtube.com")
        reply = "Opened YouTube"
    elif "downloads" in lc:
        try:
            if IS_WIN:
                os.startfile(DOWNLOADS)
        except Exception:
            pass
        reply = "Opened Downloads folder"
    elif "lock" in lc:
        if IS_WIN:
            subprocess.Popen(["rundll32.exe", "user32.dll,LockWorkStation"])
        reply = "Workstation locked"
    elif "vol up" in lc or "volume up" in lc:
        press_vk("0xAF")
        press_vk("0xAF")
        reply = "Volume raised"
    elif "vol down" in lc or "volume down" in lc:
        press_vk("0xAE")
        press_vk("0xAE")
        reply = "Volume lowered"
    elif "mute" in lc:
        press_vk("0xAD")
        reply = "Volume mute toggled"
    elif "play" in lc or "pause" in lc or "media" in lc:
        press_vk("0xB3")
        reply = "Media play/pause toggled"
    elif "scroll" in lc:
        press_vk("0x22")  # PageDown
        reply = "Scrolled down"
    elif "screenshot" in lc or "shot" in lc:
        press_vk("0x2C")  # PrintScreen
        reply = "Screenshot triggered (PrtSc)"
    elif lc.startswith("type "):
        text = cmd[5:].replace("'", "''")
        if IS_WIN and text:
            ps = f"Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait('{text}')"
            subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps])
        reply = f"Typed: {cmd[5:]}"
    else:
        reply = f"Received: {cmd}"

    LAST_REPLY = reply
    return reply


HUD_HTML = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width,initial-scale=1.0">
<title>IGRIS PC v4.0 — Mark LXXXV Turbine HUD</title>
<style>
  :root{--accent:#ffbf3f;--hot:#fff2b2;--deep:#d97706;--rgb:255,191,63;--bg:#02060d;--panel:rgba(4,12,22,.66);--bd:rgba(255,191,63,.35);--txt:#eef8ff;--mut:#7f9bb2}
  *{box-sizing:border-box;margin:0;padding:0}
  html,body{width:100%;height:100%;background:var(--bg);color:var(--txt);font-family:"Segoe UI",system-ui,sans-serif;overflow:hidden;user-select:none}
  #fx{position:fixed;inset:0;width:100vw;height:100vh;z-index:1;display:block;background:radial-gradient(circle at 50% 48%,rgba(var(--rgb),.17),rgba(var(--rgb),.04) 38%,#02060d 78%)}
  .scan{position:fixed;inset:0;z-index:2;pointer-events:none;background:repeating-linear-gradient(0deg,rgba(255,255,255,.014) 0 1px,transparent 1px 3px)}
  .app{position:relative;z-index:3;width:100vw;height:100vh;display:grid;grid-template-rows:44px 1fr auto;grid-template-columns:236px 1fr 252px;grid-template-areas:"top top top" "left mid right" "bot bot bot";gap:8px;padding:10px 14px;pointer-events:none}
  .box{pointer-events:auto;background:var(--panel);backdrop-filter:blur(10px);border:1px solid var(--bd);box-shadow:0 0 22px rgba(var(--rgb),.1);padding:8px 10px}
  .top{grid-area:top;display:flex;align-items:center;justify-content:space-between;gap:8px;padding:0 12px}
  .brand{display:flex;align-items:center;gap:8px;font-weight:900;font-size:.86rem;letter-spacing:2px;color:var(--hot);white-space:nowrap}
  .led{width:9px;height:9px;border-radius:50%;background:var(--hot);box-shadow:0 0 12px var(--accent)}
  .stats{display:flex;gap:12px;font-size:.7rem;font-variant-numeric:tabular-nums;white-space:nowrap}
  .stats b{color:var(--hot)}
  .btns{display:flex;gap:5px;white-space:nowrap}
  .btn{cursor:pointer;border:1px solid var(--bd);background:rgba(var(--rgb),.1);color:var(--txt);font-size:.66rem;font-weight:700;padding:4px 8px;text-transform:uppercase;letter-spacing:.5px}
  .btn:hover,.btn.act{background:var(--accent);color:#040810;box-shadow:0 0 12px rgba(var(--rgb),.6)}
  .btn.red{border-color:rgba(255,66,66,.6);background:rgba(255,66,66,.16);color:#ffc2c2}
  .btn.red:hover{background:#ff4242;color:#fff}
  .left{grid-area:left;display:flex;flex-direction:column;gap:8px}
  .hd{font-size:.62rem;font-weight:800;letter-spacing:1.4px;color:var(--accent);border-bottom:1px solid rgba(var(--rgb),.22);padding-bottom:3px;margin-bottom:6px;display:flex;justify-content:space-between}
  .g{display:grid;grid-template-columns:38px 1fr 38px;align-items:center;gap:6px;font-size:.68rem;margin:4px 0}
  .tr{height:6px;background:rgba(255,255,255,.08)}
  .fl{height:100%;background:linear-gradient(90deg,var(--deep),var(--accent),var(--hot));box-shadow:0 0 8px rgba(var(--rgb),.7);transition:width .4s}
  .rpm{font-size:1.3rem;font-weight:900;color:var(--hot);font-family:Consolas,monospace;text-shadow:0 0 12px rgba(var(--rgb),.7)}
  input[type=range]{width:100%;cursor:pointer;accent-color:var(--accent)}
  .mid{grid-area:mid;display:flex;flex-direction:column;justify-content:flex-end;align-items:center;pointer-events:none;padding-bottom:4px}
  .rep{pointer-events:auto;background:rgba(2,8,16,.76);border:1px solid var(--bd);padding:5px 14px;font-size:.78rem;color:#fff;max-width:92%;text-align:center}
  .lbl{font-size:.68rem;letter-spacing:3.2px;color:var(--hot);font-weight:800;margin-bottom:4px;text-shadow:0 0 12px rgba(var(--rgb),.8)}
  .right{grid-area:right;display:flex;flex-direction:column;gap:8px;min-height:0}
  .drop{cursor:pointer;border:1px dashed var(--bd);padding:7px;text-align:center;font-size:.68rem;color:var(--mut);margin-bottom:6px}
  .drop:hover{border-color:var(--accent);color:var(--hot)}
  .flist{list-style:none;display:flex;flex-direction:column;gap:4px;max-height:260px;overflow-y:auto;font-size:.68rem}
  .fi{display:flex;justify-content:space-between;gap:6px;padding:4px 6px;background:rgba(255,255,255,.04);border-left:2px solid var(--accent)}
  .fn{overflow:hidden;text-overflow:ellipsis;white-space:nowrap;flex:1}
  .bot{grid-area:bot;display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;padding:7px 12px}
  .acts{display:flex;gap:5px;flex-wrap:wrap}
  form{display:flex;gap:6px;flex:1;min-width:220px}
  input[type=text]{flex:1;padding:6px 10px;border:1px solid var(--bd);background:rgba(2,6,14,.85);color:#fff;font-size:.76rem;font-family:Consolas,monospace;outline:none}
  .toast{position:fixed;top:54px;left:50%;transform:translateX(-50%);padding:6px 14px;background:rgba(4,12,24,.94);border:1px solid var(--accent);color:var(--hot);font-size:.72rem;font-weight:700;opacity:0;pointer-events:none;transition:opacity .2s;z-index:20}
  .toast.show{opacity:1}
  @media(max-width:960px){html,body{overflow-y:auto}.app{height:auto;grid-template-columns:1fr;grid-template-rows:auto 280px auto auto auto;grid-template-areas:"top" "mid" "left" "right" "bot"}.stats{display:none}}
</style>
</head>
<body>
<canvas id="fx"></canvas>
<div class="scan"></div>
<div class="toast" id="toast"></div>
<div class="app">
  <header class="box top">
    <div class="brand"><div class="led"></div>IGRIS // MARK LXXXV v4.0</div>
    <div class="stats">
      <span>CPU <b id="cpuT">--%</b></span>
      <span>RAM <b id="ramT">--%</b></span>
      <span>DISK <b id="dskT">-- GB</b></span>
      <span>BAT <b id="batT">--%</b></span>
      <span id="hostT">PC</span>
    </div>
    <div class="btns">
      <button class="btn act" data-th="gold">Gold</button>
      <button class="btn" data-th="cyan">Cyan</button>
      <button class="btn" data-th="red">Red</button>
      <button class="btn" data-th="green">Green</button>
      <button class="btn" id="sfxBtn">🔇 SFX</button>
      <button class="btn" id="voiceBtn">🔊 Voice</button>
    </div>
  </header>

  <aside class="left">
    <div class="box">
      <div class="hd"><span>TURBINE CORE</span><span id="coreTag">NOMINAL</span></div>
      <div style="display:flex;justify-content:space-between;align-items:baseline;margin-bottom:4px">
        <span style="font-size:.6rem;color:var(--mut)">RPM</span>
        <span class="rpm" id="rpm">4,820</span>
      </div>
      <input type="range" id="thr" min="15" max="100" value="42">
      <button class="btn" id="ignBtn" style="width:100%;margin-top:6px;padding:7px">⚡ IGNITE OVERDRIVE</button>
    </div>
    <div class="box">
      <div class="hd"><span>LIVE TELEMETRY</span><span id="clk">--:--:--</span></div>
      <div class="g"><span>CPU</span><div class="tr"><div class="fl" id="cpuB"></div></div><b id="cpuP">--%</b></div>
      <div class="g"><span>RAM</span><div class="tr"><div class="fl" id="ramB"></div></div><b id="ramP">--%</b></div>
      <div class="g"><span>BAT</span><div class="tr"><div class="fl" id="batB"></div></div><b id="batP">--%</b></div>
    </div>
    <div class="box" style="font-size:.68rem">
      <div class="hd"><span>QUICK LAUNCH</span><span>PC</span></div>
      <div style="display:flex;flex-wrap:wrap;gap:5px">
        <button class="btn" onclick="sendCmd('chrome')">Chrome</button>
        <button class="btn" onclick="sendCmd('youtube')">YouTube</button>
        <button class="btn" onclick="sendCmd('downloads')">Downloads</button>
        <button class="btn" onclick="sendCmd('screenshot')">Shot</button>
      </div>
    </div>
  </aside>

  <section class="mid">
    <div class="lbl" id="lbl">SHADOW TURBINE ONLINE // CLICK CORE FOR PULSE</div>
    <div class="rep" id="rep">» Ready — press F11 for Fullscreen</div>
  </section>

  <aside class="right">
    <div class="box" style="flex:1;min-height:0;display:flex;flex-direction:column">
      <div class="hd"><span>DOWNLOADS BEAM</span><span id="fcnt">0</span></div>
      <div class="drop" id="drop">📤 Drop / Click to Send File to PC<input type="file" id="fi" style="display:none"></div>
      <ul class="flist" id="flist"></ul>
    </div>
  </aside>

  <footer class="box bot">
    <div class="acts">
      <button class="btn" onclick="sendCmd('coding mode')">Coding</button>
      <button class="btn" onclick="sendCmd('gaming mode')">Gaming</button>
      <button class="btn" onclick="sendCmd('movie mode')">Movie</button>
      <button class="btn" onclick="sendCmd('clean downloads')">Clean DL</button>
      <button class="btn" onclick="sendCmd('scroll down')">Scroll ↓</button>
      <button class="btn" onclick="sendCmd('vol up')">Vol +</button>
      <button class="btn" onclick="sendCmd('play pause')">Play/Pause</button>
      <button class="btn red" onclick="sendCmd('lock pc')">Lock</button>
    </div>
    <form id="cf">
      <input type="text" id="ci" placeholder='Command: "type Hello", "theme cyan", "clean"...' autocomplete="off">
      <button class="btn act" type="submit">RUN</button>
    </form>
  </footer>
</div>

<script>
(()=>{
  const TH={
    gold:{a:"#ffbf3f",h:"#fff2b2",d:"#d97706",r:"255,191,63"},
    cyan:{a:"#00f0ff",h:"#c8fcff",d:"#0088a8",r:"0,240,255"},
    red:{a:"#ff4242",h:"#ffd0d0",d:"#b91c1c",r:"255,66,66"},
    green:{a:"#2ee59d",h:"#d8fff0",d:"#059669",r:"46,229,157"}
  };
  let cur="gold",thrust=.42,od=false,pulse=0,sfx=false,ac=null,humG=null,humS=null,nbuf=null;
  const $=id=>document.getElementById(id);
  const toast=m=>{const t=$("toast");t.textContent=m;t.classList.add("show");clearTimeout(toast._t);toast._t=setTimeout(()=>t.classList.remove("show"),2200);};

  function setTheme(k){
    if(!TH[k])return; cur=k; const t=TH[k];
    document.documentElement.style.setProperty("--accent",t.a);
    document.documentElement.style.setProperty("--hot",t.h);
    document.documentElement.style.setProperty("--deep",t.d);
    document.documentElement.style.setProperty("--rgb",t.r);
    document.querySelectorAll("[data-th]").forEach(b=>b.classList.toggle("act",b.dataset.th===k));
    pulse=1.3;
  }
  document.querySelectorAll("[data-th]").forEach(b=>b.onclick=()=>{blade(false);setTheme(b.dataset.th);sendCmd("theme "+b.dataset.th);});

  function initAudio(){
    if(!ac){
      ac=new (window.AudioContext||window.webkitAudioContext)();
      const len=ac.sampleRate*0.8; nbuf=ac.createBuffer(1,len,ac.sampleRate);
      const d=nbuf.getChannelData(0); for(let i=0;i<len;i++)d[i]=Math.random()*2-1;
    }
    if(ac.state==="suspended")ac.resume().catch(()=>{});
    if(!humS){
      humS=ac.createOscillator(); const o2=ac.createOscillator(),f=ac.createBiquadFilter(); humG=ac.createGain();
      humS.type="sine";humS.frequency.value=41.2; o2.type="sawtooth";o2.frequency.value=82.4;
      f.type="lowpass";f.frequency.value=210;f.Q.value=4; humG.gain.value=0;
      humS.connect(humG);o2.connect(f);f.connect(humG);humG.connect(ac.destination);humS.start();o2.start();
    }
    humG.gain.setTargetAtTime(sfx?(.035+thrust*.05+(od?.04:0)):0,ac.currentTime,.15);
  }
  function blade(heavy){
    if(!sfx)return; initAudio(); const n=ac.currentTime;
    if(nbuf){const s=ac.createBufferSource();s.buffer=nbuf;const bp=ac.createBiquadFilter();bp.type="bandpass";bp.Q.value=5;bp.frequency.setValueAtTime(1200,n);bp.frequency.exponentialRampToValueAtTime(4200,n+.18);const g=ac.createGain();g.gain.setValueAtTime(.001,n);g.gain.linearRampToValueAtTime(heavy?.12:.05,n+.03);g.gain.exponentialRampToValueAtTime(.001,n+(heavy?.35:.16));s.connect(bp);bp.connect(g);g.connect(ac.destination);s.start(n);s.stop(n+.4);}
    const sub=ac.createOscillator(),sg=ac.createGain();sub.type="sine";sub.frequency.setValueAtTime(heavy?120:200,n);sub.frequency.exponentialRampToValueAtTime(heavy?28:80,n+(heavy?.48:.1));sg.gain.setValueAtTime(heavy?.22:.07,n);sg.gain.exponentialRampToValueAtTime(.001,n+(heavy?.5:.12));sub.connect(sg);sg.connect(ac.destination);sub.start(n);sub.stop(n+(heavy?.55:.14));
  }
  $("sfxBtn").onclick=()=>{sfx=!sfx;$("sfxBtn").textContent=sfx?"🔊 SFX":"🔇 SFX";$("sfxBtn").classList.toggle("act",sfx);if(sfx){initAudio();blade(true);toast("⚔️ Igris SFX Online");}else if(humG){humG.gain.setTargetAtTime(0,ac.currentTime,.1);}};
  $("voiceBtn").onclick=()=>{if(!sfx){sfx=true;$("sfxBtn").textContent="🔊 SFX";$("sfxBtn").classList.add("act");initAudio();}blade(true);pulse=1.5;try{const u=new SpeechSynthesisUtterance("Arise. Igris systems online, my lord.");u.lang="en-IN";u.rate=.9;u.pitch=.62;speechSynthesis.cancel();speechSynthesis.speak(u);}catch(e){}};
  $("thr").oninput=e=>{thrust=e.target.value/100;od=thrust>.98;updRpm();if(sfx&&humG)initAudio();};
  $("ignBtn").onclick=()=>{od=!od;thrust=od?1:.42;$("thr").value=Math.round(thrust*100);$("ignBtn").textContent=od?"🛑 COOL DOWN":"⚡ IGNITE OVERDRIVE";$("coreTag").textContent=od?"OVERDRIVE":"NOMINAL";updRpm();if(od){blade(true);pulse=1.7;toast("⚡ OVERDRIVE ENGAGED!");}};
  function updRpm(){$("rpm").textContent=Math.round(1400+thrust*8200+(od?4800:0)).toLocaleString();}

  window.sendCmd=async function(c){
    if(!c)return; blade(c.includes("lock")||c.includes("clean")); pulse=1.2;
    try{
      const r=await fetch("/cmd",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({cmd:c})});
      const j=await r.json();
      $("rep").textContent="» "+c+"  →  "+(j.reply||"OK");
      toast(j.reply||"OK");
      if(c.includes("theme gold"))setTheme("gold");
      if(c.includes("theme cyan"))setTheme("cyan");
      if(c.includes("theme red"))setTheme("red");
      if(c.includes("theme green"))setTheme("green");
      poll();
    }catch(e){$("rep").textContent="Connection error";}
  };
  $("cf").onsubmit=e=>{e.preventDefault();const v=$("ci").value.trim();if(v){sendCmd(v);$("ci").value="";}};

  async function poll(){
    try{
      const s=await (await fetch("/status")).json();
      $("cpuT").textContent=s.cpu+"%";$("cpuP").textContent=s.cpu+"%";$("cpuB").style.width=s.cpu+"%";
      $("ramT").textContent=s.ram+"%";$("ramP").textContent=s.ram+"%";$("ramB").style.width=s.ram+"%";
      $("batT").textContent=s.bat+"%";$("batP").textContent=s.bat+"%";$("batB").style.width=s.bat+"%";
      $("dskT").textContent=s.disk_gb+" GB";$("hostT").textContent=s.host;$("clk").textContent=s.time;
      if(s.theme&&s.theme!==cur)setTheme(s.theme);
    }catch(e){}
    try{
      const fl=await (await fetch("/files")).json();
      $("fcnt").textContent=fl.length;
      $("flist").innerHTML=fl.map(x=>`<li class="fi"><span class="fn">${x.name}</span><span style="color:var(--mut)">${x.size}</span></li>`).join("");
    }catch(e){}
  }
  setInterval(poll,2000); poll();

  $("drop").onclick=()=>$("fi").click();
  $("fi").onchange=async e=>{
    const f=e.target.files[0]; if(!f)return;
    const fd=new FormData();
    const buf=await f.arrayBuffer();
    await fetch("/upload?name="+encodeURIComponent(f.name),{method:"POST",body:buf});
    blade(true); toast("📤 Sent "+f.name); poll();
  };

  // Mark LXXXV 12-Blade Turbine Canvas
  const cv=$("fx"),ctx=cv.getContext("2d"); let w=0,h=0,rA=0,rB=0,rC=0;
  function rsz(){const d=Math.min(devicePixelRatio||1,2);w=innerWidth;h=innerHeight;cv.width=w*d;cv.height=h*d;ctx.setTransform(d,0,0,d,0,0);}
  addEventListener("resize",rsz); rsz();
  cv.onclick=()=>{if(!sfx){sfx=true;$("sfxBtn").textContent="🔊 SFX";$("sfxBtn").classList.add("act");initAudio();}blade(true);pulse=1.6;toast("⚡ CORE PULSE");};
  const sw=[];
  function draw(){
    ctx.clearRect(0,0,w,h); pulse*=.92;
    const sp=.012+thrust*.03+(od?.05:0)+pulse*.04; rA+=sp*.85;rB-=sp*1.4;rC+=sp*2.2;
    const cx=w*.5,cy=w>960?h*.46:h*.30,R=Math.min(w,h)*(w>960?.255:.24)*(1+pulse*.06);
    const t=TH[cur],rgb=t.r;
    const hg=ctx.createRadialGradient(cx,cy,R*.03,cx,cy,R*2);
    hg.addColorStop(0,"rgba(255,255,255,.55)");hg.addColorStop(.2,"rgba("+rgb+",.55)");hg.addColorStop(.5,"rgba("+rgb+",.14)");hg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=hg;ctx.beginPath();ctx.arc(cx,cy,R*2,0,Math.PI*2);ctx.fill();
    // Outer ticks
    ctx.save();ctx.translate(cx,cy);ctx.rotate(rA*.4);
    for(let i=0;i<60;i++){const a=i/60*Math.PI*2,m=i%5===0;ctx.strokeStyle=m?t.h:"rgba("+rgb+",.35)";ctx.lineWidth=m?2:1;ctx.beginPath();ctx.moveTo(Math.cos(a)*R*(m?.99:1.03),Math.sin(a)*R*(m?.99:1.03));ctx.lineTo(Math.cos(a)*R*1.08,Math.sin(a)*R*1.08);ctx.stroke();}
    ctx.restore();
    // 12 turbine blades
    ctx.save();ctx.translate(cx,cy);ctx.rotate(rB*.75);
    for(let i=0;i<12;i++){ctx.save();ctx.rotate(i/12*Math.PI*2);const bg=ctx.createLinearGradient(R*.42,0,R*.9,0);bg.addColorStop(0,"rgba("+rgb+",.95)");bg.addColorStop(.6,t.a);bg.addColorStop(1,"rgba("+rgb+",.15)");ctx.fillStyle=bg;ctx.beginPath();ctx.moveTo(R*.42,-R*.04);ctx.quadraticCurveTo(R*.68,-R*.16,R*.9,-R*.05);ctx.lineTo(R*.87,R*.06);ctx.quadraticCurveTo(R*.66,-R*.03,R*.42,R*.05);ctx.closePath();ctx.fill();ctx.restore();}
    ctx.restore();
    // Segmented plasma ring + red accent arc
    ctx.save();ctx.translate(cx,cy);ctx.rotate(rA*1.15);
    for(let i=0;i<10;i++){const a0=i/10*Math.PI*2+.08,a1=(i+1)/10*Math.PI*2-.08;ctx.strokeStyle=t.h;ctx.lineWidth=6;ctx.beginPath();ctx.arc(0,0,R*.77,a0,a1);ctx.stroke();}
    ctx.strokeStyle="#ff3838";ctx.lineWidth=3.5;ctx.beginPath();ctx.arc(0,0,R*.9,Math.PI*1.05,Math.PI*1.58);ctx.stroke();
    ctx.restore();
    // Inner triangle + incandescent core
    ctx.save();ctx.translate(cx,cy);ctx.rotate(rC);
    ctx.strokeStyle=t.a;ctx.lineWidth=3;ctx.beginPath();
    for(let i=0;i<3;i++){const a=i/3*Math.PI*2-Math.PI/2;const px=Math.cos(a)*R*.28,py=Math.sin(a)*R*.28;i?ctx.lineTo(px,py):ctx.moveTo(px,py);}
    ctx.closePath();ctx.stroke();
    const cg=ctx.createRadialGradient(0,0,1,0,0,R*.23);cg.addColorStop(0,"#fff");cg.addColorStop(.5,t.h);cg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=cg;ctx.beginPath();ctx.arc(0,0,R*.23,0,Math.PI*2);ctx.fill();
    ctx.restore();
    // Horizontal flare
    const fw=R*(2.5+pulse);const fg=ctx.createLinearGradient(cx-fw,cy,cx+fw,cy);
    fg.addColorStop(0,"rgba("+rgb+",0)");fg.addColorStop(.5,"rgba(255,255,255,.35)");fg.addColorStop(1,"rgba("+rgb+",0)");
    ctx.fillStyle=fg;ctx.fillRect(cx-fw,cy-2,fw*2,4);
    // Lightning arc
    if(Math.random()<(od?.9:.4+pulse*.5)){
      const a=Math.random()*Math.PI*2;ctx.strokeStyle=t.h;ctx.lineWidth=2;ctx.beginPath();ctx.moveTo(cx+Math.cos(a)*R*.22,cy+Math.sin(a)*R*.22);
      for(let s=1;s<6;s++){const fr=s/6;ctx.lineTo(cx+Math.cos(a)*R*(.22+.68*fr)+(Math.random()-.5)*22,cy+Math.sin(a)*R*(.22+.68*fr)+(Math.random()-.5)*22);}
      ctx.stroke();
    }
    if(pulse>.35)sw.push({r:R*.25,a:.85});
    for(let i=sw.length-1;i>=0;i--){sw[i].r+=18;sw[i].a*=.9;ctx.strokeStyle="rgba("+rgb+","+sw[i].a+")";ctx.lineWidth=2.5;ctx.beginPath();ctx.arc(cx,cy,sw[i].r,0,Math.PI*2);ctx.stroke();if(sw[i].a<.04)sw.splice(i,1);}
    requestAnimationFrame(draw);
  }
  updRpm(); draw();
})();
</script>
</body>
</html>
"""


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
        path = urllib.parse.urlparse(self.path).path
        if path in ("/", "/hud"):
            self._send(200, HUD_HTML, "text/html; charset=utf-8")
        elif path == "/status":
            self._send(200, json.dumps(sys_stats()))
        elif path == "/files":
            self._send(200, json.dumps(list_downloads()))
        else:
            self._send(404, json.dumps({"error": "not found"}))

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        ln = int(self.headers.get("Content-Length", 0))
        body = self.rfile.read(ln) if ln > 0 else b""
        if parsed.path == "/cmd":
            try:
                j = json.loads(body.decode("utf-8"))
                rep = execute_cmd(j.get("cmd", ""))
                self._send(200, json.dumps({"ok": True, "reply": rep}))
            except Exception as e:
                self._send(400, json.dumps({"ok": False, "error": str(e)}))
        elif parsed.path == "/upload":
            qs = urllib.parse.parse_qs(parsed.query)
            name = os.path.basename(qs.get("name", ["beam_file.bin"])[0])
            os.makedirs(DOWNLOADS, exist_ok=True)
            with open(os.path.join(DOWNLOADS, name), "wb") as f:
                f.write(body)
            self._send(200, json.dumps({"ok": True, "name": name}))
        else:
            self._send(404, json.dumps({"error": "not found"}))


def main():
    ip = local_ip()
    print(f"IGRIS PC v4.0: http://127.0.0.1:{PORT}/hud | Network: http://{ip}:{PORT}/hud")
    srv = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    threading.Thread(
        target=lambda: (time.sleep(0.8), webbrowser.open(f"http://127.0.0.1:{PORT}/hud")),
        daemon=True,
    ).start()
    try:
        srv.serve_forever()
    except KeyboardInterrupt:
        print("\nIGRIS PC stopped.")


if __name__ == "__main__":
    main()
