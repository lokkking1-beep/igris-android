#!/usr/bin/env python3
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
import json, os, re, shutil, socket, subprocess, threading, time, urllib.parse, webbrowser

PORT = 8765
HOME = Path.home()
RECV = HOME / "Downloads" / "IGRIS_Received"
DIRS = {"downloads": HOME/"Downloads", "desktop": HOME/"Desktop", "documents": HOME/"Documents"}
THEMES = {"gold": "#ffd56b", "cyan": "#38e8ff", "red": "#ff4d5a", "green": "#3dff8b"}
STATE = {"last_cmd": "", "last_reply": "Systems online, welcome back Boss.", "pulse_id": 0, "theme": "gold",
         "stats": {"cpu": 0, "ram": 0, "disk_gb": 0, "bat": None, "win": ""}}

def get_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80)); ip = s.getsockname()[0]; s.close(); return ip
    except Exception:
        return "127.0.0.1"

def _ps(sc):
    subprocess.Popen(["powershell","-NoProfile","-WindowStyle","Hidden","-Command",sc],
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

def _ps_out(sc, timeout=4):
    try:
        return (subprocess.run(["powershell","-NoProfile","-Command",sc],
                               capture_output=True, text=True, timeout=timeout).stdout or "").strip()
    except Exception:
        return ""

def stats_loop():
    while True:
        try:
            disk = round(shutil.disk_usage(str(HOME)).free / (1024**3), 1)
            raw = _ps_out(
                "$c=(Get-CimInstance Win32_Processor|Measure-Object LoadPercentage -Average).Average;"
                "$o=Get-CimInstance Win32_OperatingSystem;"
                "$r=[math]::Round((($o.TotalVisibleMemorySize-$o.FreePhysicalMemory)/$o.TotalVisibleMemorySize)*100);"
                "$b=Get-CimInstance Win32_Battery -EA 0|Select -First 1 -Exp EstimatedChargeRemaining;"
                "$w=(Get-Process|?{$_.MainWindowTitle -ne ''}|Select -First 1 -Exp MainWindowTitle);"
                "Write-Output \"$c|$r|$b|$w\""
            )
            p = (raw.split("|") + ["0","0","",""])[:4]
            STATE["stats"] = {"cpu":int(float(p[0] or 0)),"ram":int(float(p[1] or 0)),
                              "bat":int(float(p[2])) if p[2].strip().isdigit() else None,
                              "disk_gb":disk,"win":p[3][:34]}
        except Exception:
            pass
        time.sleep(4)

def organize_downloads():
    dl = DIRS["downloads"]
    if not dl.exists(): return "Downloads folder nahi mila"
    cats = {"Images":{".jpg",".jpeg",".png",".webp",".gif"},
            "Videos":{".mp4",".mkv",".mov",".avi"},
            "PDFs":{".pdf"},
            "Docs":{".doc",".docx",".txt",".xlsx",".pptx",".csv"},
            "Apps":{".exe",".msi",".apk"},
            "Archives":{".zip",".rar",".7z",".tar",".gz"}}
    moved = 0
    for f in dl.iterdir():
        if not f.is_file(): continue
        ext = f.suffix.lower()
        for cname, exts in cats.items():
            if ext in exts:
                td = dl / cname; td.mkdir(exist_ok=True)
                dest = td / f.name
                if not dest.exists():
                    shutil.move(str(f), str(dest)); moved += 1
                break
    return f"Downloads organized! {moved} files sorted."

HUD_HTML = r"""<!DOCTYPE html><html><head><meta charset="UTF-8"><title>IGRIS v3.0 — Iron Man HUD</title>
<style>
:root{--c:#ffd56b}*{box-sizing:border-box;margin:0;padding:0}
html,body{width:100%;height:100%;background:#04060d;color:var(--c);font-family:'Segoe UI',system-ui,sans-serif;overflow:hidden}
canvas{position:fixed;inset:0}
.hud{position:fixed;inset:0;display:flex;flex-direction:column;justify-content:space-between;padding:18px 22px;pointer-events:none}
.row{display:flex;justify-content:space-between;align-items:center;gap:8px;flex-wrap:wrap}
.b{padding:6px 12px;border-radius:999px;font-size:12px;border:1px solid var(--c);background:rgba(8,10,18,.72);color:var(--c);pointer-events:auto}
.btns{display:flex;gap:6px;pointer-events:auto}
.btns button{padding:4px 9px;border-radius:8px;border:1px solid var(--c);background:rgba(12,14,22,.8);color:var(--c);cursor:pointer;font-size:11px}
.panel{position:fixed;right:18px;bottom:76px;width:260px;background:rgba(8,10,18,.82);border:1px solid var(--c);border-radius:12px;padding:9px;font-size:12px;pointer-events:auto;max-height:200px;overflow:auto}
.drop{border:1px dashed var(--c);border-radius:8px;padding:7px;text-align:center;margin-bottom:7px;cursor:pointer}
.fitem{display:flex;justify-content:space-between;padding:3px 0;border-bottom:1px solid rgba(255,255,255,.07)}
.fitem a{color:var(--c);text-decoration:none;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:195px}
.bot{text-align:center}.cmd{font-size:19px;color:#fff;font-weight:600;margin-bottom:4px;text-shadow:0 0 14px var(--c)}.rep{font-size:13px;opacity:.9}
</style></head><body><canvas id="c"></canvas>
<div class="hud">
  <div class="row">
    <div class="b">IGRIS v3.0 · __IP__</div>
    <div class="b" id="stats">CPU --% · RAM --% · Disk --GB</div>
    <div class="btns">
      <button onclick="send('theme gold')">Gold</button>
      <button onclick="send('theme cyan')">Cyan</button>
      <button onclick="send('theme red')">Red</button>
      <button onclick="send('theme green')">Green</button>
    </div>
  </div>
  <div class="bot">
    <div class="cmd" id="cmd">IGRIS · ARISE</div>
    <div class="rep" id="rep">Systems online, welcome back Boss.</div>
    <div class="btns" style="justify-content:center;margin-top:8px">
      <button onclick="send('coding mode')">Coding</button>
      <button onclick="send('movie mode')">Movie</button>
      <button onclick="send('downloads saaf karo')">Clean DL</button>
      <button onclick="send('scroll down')">Scroll ↓</button>
      <button onclick="send('lock')">Lock</button>
    </div>
  </div>
</div>
<div class="panel">
  <div class="drop" id="drop">Drop file / Click to send</div>
  <input type="file" id="fin" style="display:none">
  <div id="flist">Loading files...</div>
</div>
<script>
const colMap={gold:'#ffd56b',cyan:'#38e8ff',red:'#ff4d5a',green:'#3dff8b'};
let col='#ffd56b',e=0,lp=0,rot=0;
const c=document.getElementById('c'),x=c.getContext('2d');let W,H;
const rs=()=>{W=c.width=innerWidth;H=c.height=innerHeight};addEventListener('resize',rs);rs();
const ns=Array.from({length:64},()=>({t:Math.random()*6.28,p:Math.acos(2*Math.random()-1),r:128+Math.random()*58,s:(Math.random()-.5)*.008}));
(function d(){x.fillStyle='rgba(4,6,13,.24)';x.fillRect(0,0,W,H);const cx=W/2,cy=H/2;e*=.93;rot+=.005+e*.028;
x.save();x.translate(cx,cy);x.rotate(rot*1.5);x.strokeStyle=col;x.globalAlpha=.3+e*.4;x.lineWidth=1.5;x.setLineDash([24,14]);
x.beginPath();x.arc(0,0,175+e*32,0,6.28);x.stroke();x.rotate(-rot*2.6);x.setLineDash([10,18]);
x.beginPath();x.arc(0,0,205+e*44,0,6.28);x.stroke();x.setLineDash([]);x.restore();x.globalAlpha=1;
const pts=ns.map(n=>{n.t+=n.s;const rr=n.r+e*28,z=rr*Math.sin(n.p)*Math.sin(n.t+rot),s=420/(420+z);return{x:cx+rr*Math.sin(n.p)*Math.cos(n.t+rot)*s,y:cy+rr*Math.cos(n.p)*s,s}});
for(let i=0;i<pts.length;i++)for(let j=i+1;j<pts.length;j++){const dd=Math.hypot(pts[i].x-pts[j].x,pts[i].y-pts[j].y);if(dd<78){x.strokeStyle=col;x.globalAlpha=(1-dd/78)*(.28+e*.35);x.beginPath();x.moveTo(pts[i].x,pts[i].y);x.lineTo(pts[j].x,pts[j].y);x.stroke()}}
x.globalAlpha=1;for(const p of pts){x.fillStyle=col;x.beginPath();x.arc(p.x,p.y,1.8*p.s+e,0,6.28);x.fill()}
requestAnimationFrame(d)})();
function send(t){fetch('/cmd',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({cmd:t})}).then(()=>e=1)}
try{if('speechSynthesis'in window)document.body.addEventListener('click',()=>{speechSynthesis.speak(new SpeechSynthesisUtterance('Systems online, welcome back Boss.'))},{once:true})}catch(_){}
async function poll(){try{const d=await(await fetch('/status')).json();if(d.theme&&colMap[d.theme]){col=colMap[d.theme];document.documentElement.style.setProperty('--c',col)}
if(d.pulse_id!==lp){lp=d.pulse_id;e=1}if(d.last_cmd)cmd.textContent='» '+d.last_cmd;if(d.last_reply)rep.textContent=d.last_reply;
const s=d.stats||{};stats.textContent=`CPU ${s.cpu||0}% · RAM ${s.ram||0}% · Disk ${s.disk_gb||0}GB`+(s.bat!=null?` · Bat ${s.bat}%`:'')+(s.win?` · ${s.win}`:'');}catch(_){}}
async function loadFiles(){try{const fs=await(await fetch('/files')).json();flist.innerHTML=fs.map(f=>`<div class="fitem"><a href="/download?dir=${f.dir}&name=${encodeURIComponent(f.name)}">📄 ${f.name}</a><span>${f.dir}</span></div>`).join('');}catch(_){}}
const drop=document.getElementById('drop'),fin=document.getElementById('fin');drop.onclick=()=>fin.click();
async function up(f){if(!f)return;drop.textContent='Uploading...';await fetch('/upload?name='+encodeURIComponent(f.name),{method:'POST',body:f});drop.textContent='Saved: '+f.name;loadFiles();setTimeout(()=>drop.textContent='Drop file / Click to send',2200)}
fin.onchange=()=>up(fin.files[0]);drop.ondragover=v=>v.preventDefault();drop.ondrop=v=>{v.preventDefault();up(v.dataTransfer.files[0])};
setInterval(poll,700);loadFiles();setInterval(loadFiles,10000);
</script></body></html>"""

def run_cmd(raw):
    c = re.sub(r"^(pc|computer|laptop)\s*(par|pe|me|mein|ka|ko)?\s*", "", raw.strip().lower()).strip()
    # Themes
    for t in THEMES:
        if f"theme {t}" in c or (t in c and "theme" in c):
            STATE["theme"] = t; return f"HUD theme -> {t.upper()}"
    # Workspace Modes
    if "coding mode" in c:
        subprocess.Popen(["cmd","/c","code"]); subprocess.Popen(["cmd","/c","start","chrome"])
        STATE["theme"] = "cyan"; return "Coding Mode activated! (VS Code + Chrome + Cyan HUD)"
    if "gaming mode" in c:
        _ps("(New-Object -ComObject Shell.Application).MinimizeAll();$w=New-Object -ComObject WScript.Shell;1..8|%{$w.SendKeys([char]175)}")
        STATE["theme"] = "red"; return "Gaming Mode activated! (Red Overdrive)"
    if "movie mode" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('f')")
        STATE["theme"] = "gold"; return "Movie Mode activated!"
    # Voice-to-PC Live Typing
    if c.startswith("type "):
        txt = raw.split(" ", 1)[1].replace("'", "''")
        _ps(f"Set-Clipboard -Value '{txt}'; Start-Sleep -Milliseconds 120; (New-Object -ComObject WScript.Shell).SendKeys('^v')")
        return f"Typed on PC: {txt[:40]}"
    # Organize Downloads
    if "downloads saaf" in c or "organize download" in c or "clean download" in c:
        return organize_downloads()
    # Scroll / Click
    if "scroll down" in c: _ps("(New-Object -ComObject WScript.Shell).SendKeys('{PGDN}')"); return "Scrolled down"
    if "scroll up" in c: _ps("(New-Object -ComObject WScript.Shell).SendKeys('{PGUP}')"); return "Scrolled up"
    # Screenshot
    if "screenshot" in c:
        out = HOME / "Desktop" / f"igris_shot_{int(time.time())}.png"
        _ps(f"Add-Type -AssemblyName System.Windows.Forms,System.Drawing;$b=[System.Windows.Forms.Screen]::PrimaryScreen.Bounds;$bmp=New-Object System.Drawing.Bitmap($b.Width,$b.Height);$g=[System.Drawing.Graphics]::FromImage($bmp);$g.CopyFromScreen($b.Location,[System.Drawing.Point]::Empty,$b.Size);$bmp.Save('{out}')")
        return f"Screenshot saved: {out.name}"
    # Apps
    apps = {"chrome":["cmd","/c","start","chrome"],"vscode":["cmd","/c","code"],"vs code":["cmd","/c","code"],
            "notepad":["notepad.exe"],"calc":["calc.exe"],"explorer":["explorer.exe"],"cmd":["cmd","/c","start","cmd"],
            "settings":["cmd","/c","start","ms-settings:"],"task manager":["taskmgr.exe"]}
    if any(v in c for v in ["open","kholo","khol","chalu","chalao","start","launch"]):
        for k, a in apps.items():
            if k in c: subprocess.Popen(a); return f"PC par {k} khol diya!"
    # Media & Volume
    if any(k in c for k in ["play","pause","rok"]): _ps("(New-Object -ComObject WScript.Shell).SendKeys([char]179)"); return "Play/Pause!"
    if any(k in c for k in ["volume up","volume badha","awaz tej"]): _ps("$w=New-Object -ComObject WScript.Shell;1..5|%{$w.SendKeys([char]175)}"); return "Volume UP!"
    if any(k in c for k in ["volume down","volume kam","awaz kam"]): _ps("$w=New-Object -ComObject WScript.Shell;1..5|%{$w.SendKeys([char]174)}"); return "Volume DOWN!"
    if any(k in c for k in ["mute","silent"]): _ps("(New-Object -ComObject WScript.Shell).SendKeys([char]173)"); return "Mute toggled!"
    # Window / Power
    if "minimize" in c or "desktop dikhao" in c: _ps("(New-Object -ComObject Shell.Application).MinimizeAll()"); return "Minimized all!"
    if "next tab" in c: _ps("(New-Object -ComObject WScript.Shell).SendKeys('^{TAB}')"); return "Next tab!"
    if "close tab" in c: _ps("(New-Object -ComObject WScript.Shell).SendKeys('^w')"); return "Closed tab!"
    if "lock" in c:
        STATE["theme"] = "red"; subprocess.Popen(["rundll32.exe","user32.dll,LockWorkStation"]); return "EMERGENCY LOCK!"
    if "sleep" in c: subprocess.Popen(["rundll32.exe","powrprof.dll,SetSuspendState","0,1,0"]); return "PC sleeping!"
    if "shutdown confirm" in c: subprocess.Popen(["shutdown","/s","/t","5"]); return "Shutting down in 5s!"
    if "restart confirm" in c: subprocess.Popen(["shutdown","/r","/t","5"]); return "Restarting in 5s!"
    if "shutdown" in c or "restart" in c: return "Safety: 'shutdown confirm' ya 'restart confirm' bolo!"
    for fn, fp in DIRS.items():
        if fn in c and fp.exists(): os.startfile(str(fp)); return f"{fn.title()} opened!"
    if "youtube" in c:
        q = re.sub(r"(youtube|par|pe|open|kholo|search|karo|play|video)", " ", c).strip()
        url = "https://www.youtube.com" if not q else f"https://www.youtube.com/results?search_query={urllib.parse.quote(q)}"
        subprocess.Popen(["cmd","/c","start",url]); return f"YouTube: {q or 'home'}"
    return f"Received: {raw}"

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): return
    def _s(self, code, b, ct, extra=None):
        self.send_response(code); self.send_header("Content-Type", ct)
        self.send_header("Content-Length", str(len(b))); self.send_header("Access-Control-Allow-Origin", "*")
        if extra:
            for k, v in extra.items(): self.send_header(k, v)
        self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        pr = urllib.parse.urlparse(self.path); qs = urllib.parse.parse_qs(pr.query)
        if pr.path in ("/","/hud"): self._s(200, HUD_HTML.replace("__IP__", get_ip()).encode("utf-8"), "text/html; charset=utf-8")
        elif pr.path == "/status": self._s(200, json.dumps(STATE).encode(), "application/json")
        elif pr.path == "/clip": self._s(200, json.dumps({"text": _ps_out("Get-Clipboard")}).encode(), "application/json")
        elif pr.path == "/files":
            out = []
            for dn, dp in DIRS.items():
                if not dp.exists(): continue
                for x in sorted([i for i in dp.iterdir() if i.is_file()], key=lambda p: p.stat().st_mtime, reverse=True)[:5]:
                    out.append({"dir": dn, "name": x.name})
            self._s(200, json.dumps(out).encode(), "application/json")
        elif pr.path == "/download":
            dn = (qs.get("dir",[""])[0] or "").lower(); nm = os.path.basename(qs.get("name",[""])[0] or "")
            base = DIRS.get(dn)
            if base and nm and (base/nm).is_file():
                self._s(200, (base/nm).read_bytes(), "application/octet-stream", {"Content-Disposition": f'attachment; filename="{nm}"'})
            else: self._s(404, b"404", "text/plain")
        else: self._s(404, b"404", "text/plain")
    def do_POST(self):
        pr = urllib.parse.urlparse(self.path); qs = urllib.parse.parse_qs(pr.query)
        ln = int(self.headers.get("Content-Length","0") or 0); body = self.rfile.read(ln)
        if pr.path == "/upload":
            RECV.mkdir(parents=True, exist_ok=True)
            nm = os.path.basename(qs.get("name",["upload.bin"])[0] or "upload.bin")
            (RECV/nm).write_bytes(body); STATE["last_reply"] = f"Saved: {nm}"; STATE["pulse_id"] += 1
            self._s(200, json.dumps({"ok":True}).encode(), "application/json")
        elif pr.path == "/cmd":
            raw = body.decode("utf-8","replace")
            try: cmd = str(json.loads(raw).get("cmd","")).strip()
            except Exception: cmd = raw.strip()
            rep = run_cmd(cmd); STATE["last_cmd"] = cmd; STATE["last_reply"] = rep; STATE["pulse_id"] += 1
            self._s(200, json.dumps({"ok":True,"reply":rep}).encode(), "application/json")
        else: self._s(404, b"{}", "application/json")

if __name__ == "__main__":
    threading.Thread(target=stats_loop, daemon=True).start()
    print(f"IGRIS PC v3.0: http://127.0.0.1:{PORT}/hud | Network: http://{get_ip()}:{PORT}/hud")
    threading.Timer(1.1, lambda: webbrowser.open(f"http://127.0.0.1:{PORT}/hud")).start()
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
