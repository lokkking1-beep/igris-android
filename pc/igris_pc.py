#!/usr/bin/env python3
from http.server import ThreadingHTTPServer, BaseHTTPRequestHandler
from pathlib import Path
import json, os, re, socket, subprocess, threading, time, urllib.parse, webbrowser

PORT = 8765
USER_HOME = Path.home()
ALLOWED_DIRS = [USER_HOME / "Desktop", USER_HOME / "Downloads", USER_HOME / "Documents"]
STATE = {"last_cmd": "", "last_reply": "IGRIS PC Ready! Phone se connect karo.", "pulse_id": 0, "history": []}

def get_ip():
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        return ip
    except Exception:
        return "127.0.0.1"

HUD_HTML = """<!DOCTYPE html><html><head><meta charset="UTF-8"><title>IGRIS PC</title>
<style>*{box-sizing:border-box;margin:0;padding:0}html,body{width:100%;height:100%;background:#04060d;color:#ffd56b;font-family:'Segoe UI',system-ui,sans-serif;overflow:hidden}
canvas{position:fixed;inset:0}.hud{position:fixed;inset:0;display:flex;flex-direction:column;justify-content:space-between;align-items:center;padding:28px;pointer-events:none}
.top{width:100%;display:flex;justify-content:space-between}.b{padding:6px 14px;border-radius:999px;font-size:12px;border:1px solid rgba(255,204,77,.35);background:rgba(20,16,6,.6)}
.bot{text-align:center;max-width:760px}.cmd{font-size:20px;color:#fff4d2;font-weight:600;margin-bottom:6px}.rep{font-size:14px;color:rgba(255,224,150,.85)}
</style></head><body><canvas id="c"></canvas><div class="hud"><div class="top"><div class="b">IGRIS · PORTABLE PC HUD</div><div class="b" id="ip">IP: """ + get_ip() + """</div></div>
<div class="bot"><div class="cmd" id="cmd">IGRIS · ARISE</div><div class="rep" id="rep">Ready for phone voice commands...</div></div></div>
<script>
const c=document.getElementById('c'),x=c.getContext('2d');let W,H,e=0,lp=0,rot=0;
const rs=()=>{W=c.width=innerWidth;H=c.height=innerHeight};addEventListener('resize',rs);rs();
const ns=Array.from({length:56},()=>({t:Math.random()*6.28,p:Math.acos(2*Math.random()-1),r:130+Math.random()*55,s:(Math.random()-.5)*.008}));
(function d(){x.fillStyle='rgba(4,6,13,.24)';x.fillRect(0,0,W,H);const cx=W/2,cy=H/2;e*=.94;rot+=.005+e*.025;
const g=x.createRadialGradient(cx,cy,10,cx,cy,260+e*60);g.addColorStop(0,'rgba(255,224,130,'+(.4+e*.35)+')');g.addColorStop(.5,'rgba(255,168,30,.12)');g.addColorStop(1,'rgba(4,6,13,0)');
x.fillStyle=g;x.beginPath();x.arc(cx,cy,260+e*60,0,6.28);x.fill();
const pts=ns.map(n=>{n.t+=n.s;const rr=n.r+e*28,z=rr*Math.sin(n.p)*Math.sin(n.t+rot),s=420/(420+z);return{x:cx+rr*Math.sin(n.p)*Math.cos(n.t+rot)*s,y:cy+rr*Math.cos(n.p)*s,s}});
for(let i=0;i<pts.length;i++)for(let j=i+1;j<pts.length;j++){const dd=Math.hypot(pts[i].x-pts[j].x,pts[i].y-pts[j].y);if(dd<78){x.strokeStyle='rgba(255,205,92,'+(1-dd/78)*.3+')';x.beginPath();x.moveTo(pts[i].x,pts[i].y);x.lineTo(pts[j].x,pts[j].y);x.stroke()}}
for(const p of pts){x.fillStyle='rgba(255,232,160,.8)';x.beginPath();x.arc(p.x,p.y,1.8*p.s+e,0,6.28);x.fill()}
requestAnimationFrame(d)})();
setInterval(async()=>{try{const d=await(await fetch('/status')).json();if(d.pulse_id!==lp){lp=d.pulse_id;e=1}if(d.last_cmd)cmd.textContent='» '+d.last_cmd;if(d.last_reply)rep.textContent=d.last_reply}catch(_){}},600);
</script></body></html>"""

def _ps(sc):
    subprocess.Popen(["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", sc], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)

def run_cmd(raw):
    c = re.sub(r"^(pc|computer|laptop)\s*(par|pe|me|mein|ka|ko)?\s*", "", raw.strip().lower()).strip()
    apps = {"chrome":["cmd","/c","start","chrome"],"vscode":["cmd","/c","code"],"vs code":["cmd","/c","code"],"notepad":["notepad.exe"],"calc":["calc.exe"],"calculator":["calc.exe"],"explorer":["explorer.exe"],"cmd":["cmd","/c","start","cmd"],"settings":["cmd","/c","start","ms-settings:"],"task manager":["taskmgr.exe"]}
    if any(v in c for v in ["open","kholo","khol","chalu","chalao","start","launch"]):
        for k, a in apps.items():
            if k in c:
                subprocess.Popen(a); return f"PC par {k} khol diya!"
    if any(k in c for k in ["volume up","volume badha","awaz tej","awaz badha"]):
        _ps("$w=New-Object -ComObject WScript.Shell;1..5|%{$w.SendKeys([char]175)}"); return "PC volume badha diya!"
    if any(k in c for k in ["volume down","volume kam","awaz kam","awaz dheemi"]):
        _ps("$w=New-Object -ComObject WScript.Shell;1..5|%{$w.SendKeys([char]174)}"); return "PC volume kam kar diya!"
    if any(k in c for k in ["mute","silent","chup"]):
        _ps("$w=New-Object -ComObject WScript.Shell;$w.SendKeys([char]173)"); return "PC mute toggle kar diya!"
    if "lock" in c:
        subprocess.Popen(["rundll32.exe","user32.dll,LockWorkStation"]); return "PC lock kar diya!"
    for fn, fp in [("downloads",USER_HOME/"Downloads"),("desktop",USER_HOME/"Desktop"),("documents",USER_HOME/"Documents")]:
        if fn in c and fp.exists():
            os.startfile(str(fp)); return f"{fn.title()} folder khol diya!"
    if "youtube" in c:
        q = re.sub(r"(youtube|par|pe|open|kholo|search|karo|play|video)", " ", c).strip()
        url = "https://www.youtube.com" if not q else f"https://www.youtube.com/results?search_query={urllib.parse.quote(q)}"
        subprocess.Popen(["cmd","/c","start",url]); return f"PC YouTube: {q or 'home'}"
    return f"PC command received: {raw}"

class H(BaseHTTPRequestHandler):
    def log_message(self, *a): return
    def _s(self, code, b, ct):
        self.send_response(code); self.send_header("Content-Type", ct)
        self.send_header("Content-Length", str(len(b))); self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers(); self.wfile.write(b)
    def do_GET(self):
        if self.path in ("/","/hud"): self._s(200, HUD_HTML.encode(), "text/html; charset=utf-8")
        elif self.path.startswith("/status"): self._s(200, json.dumps(STATE).encode(), "application/json")
        else: self._s(404, b"404", "text/plain")
    def do_POST(self):
        if self.path != "/cmd": self._s(404, b"{}", "application/json"); return
        ln = int(self.headers.get("Content-Length","0") or 0)
        raw = self.rfile.read(ln).decode("utf-8","replace")
        try: cmd = str(json.loads(raw).get("cmd","")).strip()
        except Exception: cmd = raw.strip()
        rep = run_cmd(cmd)
        STATE["last_cmd"] = cmd; STATE["last_reply"] = rep; STATE["pulse_id"] += 1
        self._s(200, json.dumps({"ok": True, "reply": rep}).encode(), "application/json")

if __name__ == "__main__":
    ip = get_ip()
    print(f"IGRIS PC HUD: http://127.0.0.1:{PORT}/hud")
    print(f"Phone URL (same Wi-Fi / USB Tethering): http://{ip}:{PORT}/cmd")
    threading.Timer(1.2, lambda: webbrowser.open(f"http://127.0.0.1:{PORT}/hud")).start()
    ThreadingHTTPServer(("0.0.0.0", PORT), H).serve_forever()
