#!/usr/bin/env python3
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
import json, os, re, shutil, socket, subprocess, threading, time, urllib.parse, webbrowser

PORT = 8765
USER_HOME = Path.home()
RECV_DIR = USER_HOME / "Downloads" / "IGRIS_Received"
ALLOWED_DIRS = {
    "downloads": USER_HOME / "Downloads",
    "desktop": USER_HOME / "Desktop",
    "documents": USER_HOME / "Documents",
}
STATE = {
    "last_cmd": "",
    "last_reply": "IGRIS PC v2.0 Ready!",
    "pulse_id": 0,
    "stats": {"cpu": 0, "ram": 0, "disk_gb": 0, "bat": None},
}

def get_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80)); ip = s.getsockname()[0]; s.close(); return ip
    except Exception:
        return "127.0.0.1"

def _ps(sc):
    subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", sc],
                     stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

def _ps_out(sc, timeout=4):
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-Command", sc],
                           capture_output=True, text=True, timeout=timeout)
        return (r.stdout or "").strip()
    except Exception:
        return ""

def stats_loop():
    while True:
        try:
            du = shutil.disk_usage(str(USER_HOME))
            disk_gb = round(du.free / (1024**3), 1)
            raw = _ps_out(
                "$c=(Get-CimInstance Win32_Processor | Measure-Object LoadPercentage -Average).Average; "
                "$o=Get-CimInstance Win32_OperatingSystem; "
                "$r=[math]::Round((($o.TotalVisibleMemorySize-$o.FreePhysicalMemory)/$o.TotalVisibleMemorySize)*100); "
                "$b=Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue | Select-Object -First 1 -ExpandProperty EstimatedChargeRemaining; "
                "Write-Output \"$c|$r|$b\""
            )
            parts = (raw.split("|") + ["0", "0", ""])[:3]
            STATE["stats"] = {
                "cpu": int(float(parts[0] or 0)),
                "ram": int(float(parts[1] or 0)),
                "bat": int(float(parts[2])) if parts[2].strip().isdigit() else None,
                "disk_gb": disk_gb,
            }
        except Exception:
            pass
        time.sleep(4)

HUD_HTML = r"""<!DOCTYPE html><html><head><meta charset="UTF-8"><title>IGRIS PC v2.0</title>
<style>
*{box-sizing:border-box;margin:0;padding:0}
html,body{width:100%;height:100%;background:#04060d;color:#ffd56b;font-family:'Segoe UI',system-ui,sans-serif;overflow:hidden}
canvas{position:fixed;inset:0}
.hud{position:fixed;inset:0;display:flex;flex-direction:column;justify-content:space-between;padding:20px 24px;pointer-events:none}
.row{width:100%;display:flex;justify-content:space-between;align-items:center;gap:10px;flex-wrap:wrap}
.b{padding:6px 13px;border-radius:999px;font-size:12px;border:1px solid rgba(255,204,77,.35);background:rgba(16,13,5,.7);color:#ffd56b;pointer-events:auto}
.panel{position:fixed;right:20px;bottom:84px;width:270px;background:rgba(10,12,22,.82);border:1px solid rgba(255,204,77,.28);border-radius:14px;padding:10px;font-size:12px;pointer-events:auto;max-height:220px;overflow:auto}
.drop{border:1px dashed rgba(255,204,77,.45);border-radius:8px;padding:8px;text-align:center;margin-bottom:8px;cursor:pointer;color:#ffe6a3}
.fitem{display:flex;justify-content:space-between;padding:3px 0;border-bottom:1px solid rgba(255,255,255,.06)}
.fitem a{color:#ffd56b;text-decoration:none;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;max-width:210px}
.bot{width:100%;text-align:center}.cmd{font-size:19px;color:#fff4d2;font-weight:600;margin-bottom:4px}.rep{font-size:13px;color:rgba(255,224,150,.85)}
</style></head><body><canvas id="c"></canvas>
<div class="hud">
  <div class="row">
    <div class="b">IGRIS v2.0 · PORTABLE PC HUB</div>
    <div class="b" id="stats">CPU --% · RAM --% · Disk --GB</div>
    <div class="b" id="ip">IP: __IP__</div>
  </div>
  <div class="bot">
    <div class="cmd" id="cmd">IGRIS · ARISE</div>
    <div class="rep" id="rep">Ready for phone voice commands...</div>
  </div>
</div>
<div class="panel">
  <div class="drop" id="drop">Drop file / Click to send to PC</div>
  <input type="file" id="fin" style="display:none">
  <div id="flist" style="color:rgba(255,230,170,.75)">Loading PC files...</div>
</div>
<script>
const c=document.getElementById('c'),x=c.getContext('2d');let W,H,e=0,lp=0,rot=0;
const rs=()=>{W=c.width=innerWidth;H=c.height=innerHeight};addEventListener('resize',rs);rs();
const ns=Array.from({length:60},()=>({t:Math.random()*6.28,p:Math.acos(2*Math.random()-1),r:130+Math.random()*55,s:(Math.random()-.5)*.008}));
(function d(){x.fillStyle='rgba(4,6,13,.24)';x.fillRect(0,0,W,H);const cx=W/2,cy=H/2;e*=.94;rot+=.005+e*.025;
const g=x.createRadialGradient(cx,cy,10,cx,cy,260+e*60);g.addColorStop(0,'rgba(255,224,130,'+(.4+e*.35)+')');g.addColorStop(.5,'rgba(255,168,30,.12)');g.addColorStop(1,'rgba(4,6,13,0)');
x.fillStyle=g;x.beginPath();x.arc(cx,cy,260+e*60,0,6.28);x.fill();
const pts=ns.map(n=>{n.t+=n.s;const rr=n.r+e*28,z=rr*Math.sin(n.p)*Math.sin(n.t+rot),s=420/(420+z);return{x:cx+rr*Math.sin(n.p)*Math.cos(n.t+rot)*s,y:cy+rr*Math.cos(n.p)*s,s}});
for(let i=0;i<pts.length;i++)for(let j=i+1;j<pts.length;j++){const dd=Math.hypot(pts[i].x-pts[j].x,pts[i].y-pts[j].y);if(dd<78){x.strokeStyle='rgba(255,205,92,'+(1-dd/78)*.3+')';x.beginPath();x.moveTo(pts[i].x,pts[i].y);x.lineTo(pts[j].x,pts[j].y);x.stroke()}}
for(const p of pts){x.fillStyle='rgba(255,232,160,.8)';x.beginPath();x.arc(p.x,p.y,1.8*p.s+e,0,6.28);x.fill()}
requestAnimationFrame(d)})();

async function poll(){try{const d=await(await fetch('/status')).json();if(d.pulse_id!==lp){lp=d.pulse_id;e=1}
if(d.last_cmd)cmd.textContent='» '+d.last_cmd;if(d.last_reply)rep.textContent=d.last_reply;
const s=d.stats||{};stats.textContent=`CPU ${s.cpu||0}% · RAM ${s.ram||0}% · Disk ${s.disk_gb||0}GB`+(s.bat!=null?` · Bat ${s.bat}%`:'');}catch(_){}}
async function loadFiles(){try{const fs=await(await fetch('/files')).json();
flist.innerHTML=fs.map(f=>`<div class="fitem"><a href="/download?dir=${f.dir}&name=${encodeURIComponent(f.name)}">📄 ${f.name}</a><span>${f.dir}</span></div>`).join('');}catch(_){}}
const drop=document.getElementById('drop'),fin=document.getElementById('fin');
drop.onclick=()=>fin.click();
async function sendFile(file){if(!file)return;drop.textContent='Uploading...';
await fetch('/upload?name='+encodeURIComponent(file.name),{method:'POST',body:file});
drop.textContent='Saved: '+file.name;loadFiles();setTimeout(()=>drop.textContent='Drop file / Click to send to PC',2500);}
fin.onchange=()=>sendFile(fin.files[0]);
drop.ondragover=ev=>{ev.preventDefault();drop.style.borderColor='#ffd56b'};
drop.ondrop=ev=>{ev.preventDefault();sendFile(ev.dataTransfer.files[0])};
setInterval(poll,700);loadFiles();setInterval(loadFiles,10000);
</script></body></html>"""

def run_cmd(raw):
    c = re.sub(r"^(pc|computer|laptop)\s*(par|pe|me|mein|ka|ko)?\s*", "", raw.strip().lower()).strip()
    apps = {"chrome":["cmd","/c","start","chrome"],"vscode":["cmd","/c","code"],"vs code":["cmd","/c","code"],
            "notepad":["notepad.exe"],"calc":["calc.exe"],"calculator":["calc.exe"],"explorer":["explorer.exe"],
            "cmd":["cmd","/c","start","cmd"],"settings":["cmd","/c","start","ms-settings:"],"task manager":["taskmgr.exe"]}
    if any(v in c for v in ["open","kholo","khol","chalu","chalao","start","launch"]):
        for k, a in apps.items():
            if k in c: subprocess.Popen(a); return f"PC par {k} khol diya!"
    # Media & YouTube controls
    if any(k in c for k in ["play","pause","rok","roko"]):
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys([char]179)"); return "Play/Pause toggled!"
    if "next track" in c or "next song" in c or "agla gaana" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys([char]176)"); return "Next track!"
    if "previous" in c or "prev" in c or "pichla" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys([char]177)"); return "Previous track!"
    if "fullscreen" in c or "full screen" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('f')"); return "Fullscreen toggled!"
    if "skip" in c or "aage badhao" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('l')"); return "Skipped +10s!"
    if "rewind" in c or "peeche" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('j')"); return "Rewind -10s!"
    # Volume
    if any(k in c for k in ["volume up","volume badha","awaz tej","awaz badha"]):
        _ps("$w=New-Object -ComObject WScript.Shell;1..5|%{$w.SendKeys([char]175)}"); return "PC volume UP!"
    if any(k in c for k in ["volume down","volume kam","awaz kam","awaz dheemi"]):
        _ps("$w=New-Object -ComObject WScript.Shell;1..5|%{$w.SendKeys([char]174)}"); return "PC volume DOWN!"
    if any(k in c for k in ["mute","silent","chup"]):
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys([char]173)"); return "PC mute toggled!"
    # Clipboard
    if c.startswith("copy "):
        txt = raw.split(" ", 2)[-1].replace("'", "''")
        _ps(f"Set-Clipboard -Value '{txt}'"); return "Copied to PC clipboard!"
    if "clipboard" in c:
        return "PC Clipboard: " + (_ps_out("Get-Clipboard")[:120] or "(empty)")
    # Window & Power controls (safe confirm gate!)
    if "minimize" in c or "desktop dikhao" in c:
        _ps("(New-Object -ComObject Shell.Application).MinimizeAll()"); return "All windows minimized!"
    if "next tab" in c or "switch tab" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('^{TAB}')"); return "Switched tab!"
    if "close tab" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('^w')"); return "Closed tab!"
    if "close window" in c:
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys('%{F4}')"); return "Closed window!"
    if "lock" in c:
        subprocess.Popen(["rundll32.exe","user32.dll,LockWorkStation"]); return "PC locked!"
    if "sleep" in c:
        subprocess.Popen(["rundll32.exe","powrprof.dll,SetSuspendState","0,1,0"]); return "PC sleeping!"
    if "shutdown confirm" in c:
        subprocess.Popen(["shutdown","/s","/t","5"]); return "PC 5 sec me shutdown hoga!"
    if "restart confirm" in c:
        subprocess.Popen(["shutdown","/r","/t","5"]); return "PC 5 sec me restart hoga!"
    if "shutdown" in c or "restart" in c:
        return "Safety: 'shutdown confirm' ya 'restart confirm' bolo!"
    # Folders & YouTube
    for fn, fp in ALLOWED_DIRS.items():
        if fn in c and fp.exists():
            os.startfile(str(fp)); return f"{fn.title()} folder khol diya!"
    if "youtube" in c:
        q = re.sub(r"(youtube|par|pe|open|kholo|search|karo|play|video)", " ", c).strip()
        url = "https://www.youtube.com" if not q else f"https://www.youtube.com/results?search_query={urllib.parse.quote(q)}"
        subprocess.Popen(["cmd","/c","start",url]); return f"PC YouTube: {q or 'home'}"
    return f"PC command received: {raw}"

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): return
    def _s(self, code, b, ct, extra=None):
        self.send_response(code); self.send_header("Content-Type", ct)
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Access-Control-Allow-Origin", "*")
        if extra:
            for k, v in extra.items(): self.send_header(k, v)
        self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        pr = urllib.parse.urlparse(self.path)
        qs = urllib.parse.parse_qs(pr.query)
        if pr.path in ("/", "/hud"):
            self._s(200, HUD_HTML.replace("__IP__", get_ip()).encode("utf-8"), "text/html; charset=utf-8")
        elif pr.path == "/status":
            self._s(200, json.dumps(STATE).encode(), "application/json")
        elif pr.path == "/clip":
            self._s(200, json.dumps({"text": _ps_out("Get-Clipboard")}).encode(), "application/json")
        elif pr.path == "/files":
            out = []
            for dname, dp in ALLOWED_DIRS.items():
                if not dp.exists(): continue
                files = [x for x in dp.iterdir() if x.is_file()]
                for x in sorted(files, key=lambda p: p.stat().st_mtime, reverse=True)[:5]:
                    out.append({"dir": dname, "name": x.name})
            self._s(200, json.dumps(out).encode(), "application/json")
        elif pr.path == "/download":
            dn = (qs.get("dir", [""])[0] or "").lower()
            nm = os.path.basename(qs.get("name", [""])[0] or "")
            base = ALLOWED_DIRS.get(dn)
            if base and nm and (base / nm).is_file():
                self._s(200, (base / nm).read_bytes(), "application/octet-stream",
                        {"Content-Disposition": f'attachment; filename="{nm}"'})
            else:
                self._s(404, b"Not found", "text/plain")
        else:
            self._s(404, b"404", "text/plain")
    def do_POST(self):
        pr = urllib.parse.urlparse(self.path)
        qs = urllib.parse.parse_qs(pr.query)
        ln = int(self.headers.get("Content-Length", "0") or 0)
        body = self.rfile.read(ln)
        if pr.path == "/upload":
            RECV_DIR.mkdir(parents=True, exist_ok=True)
            nm = os.path.basename(qs.get("name", ["upload.bin"])[0] or "upload.bin")
            (RECV_DIR / nm).write_bytes(body)
            STATE["last_reply"] = f"File received: {nm}"; STATE["pulse_id"] += 1
            self._s(200, json.dumps({"ok": True, "saved": str(RECV_DIR / nm)}).encode(), "application/json")
        elif pr.path == "/clip":
            txt = body.decode("utf-8", "replace").replace("'", "''")
            _ps(f"Set-Clipboard -Value '{txt}'")
            self._s(200, b'{"ok":true}', "application/json")
        elif pr.path == "/cmd":
            raw = body.decode("utf-8", "replace")
            try: cmd = str(json.loads(raw).get("cmd", "")).strip()
            except Exception: cmd = raw.strip()
            rep = run_cmd(cmd)
            STATE["last_cmd"] = cmd; STATE["last_reply"] = rep; STATE["pulse_id"] += 1
            self._s(200, json.dumps({"ok": True, "reply": rep}).encode(), "application/json")
        else:
            self._s(404, b"{}", "application/json")

if __name__ == "__main__":
    threading.Thread(target=stats_loop, daemon=True).start()
    print(f"IGRIS PC v2.0: http://127.0.0.1:{PORT}/hud")
    print(f"Network URL: http://{get_ip()}:{PORT}/hud")
    threading.Timer(1.2, lambda: webbrowser.open(f"http://127.0.0.1:{PORT}/hud")).start()
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
