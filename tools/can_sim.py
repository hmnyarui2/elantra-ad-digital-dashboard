#!/usr/bin/env python3
"""
아반떼 게이지 테스트용 CAN 시뮬레이터 (PC → 폰).

브라우저 슬라이더로 RPM·속도·클러치 등을 조절하면, 앱과 같은 형식의
CAN 프레임(0x316, 0x329, 0x220, 0x492)을 만들어 adb 포워딩으로 폰 앱에 보냄.
실제 차에는 아무것도 보내지 않음.

사용:
  1) 폰을 USB로 연결 (USB 디버깅 ON), 앱 실행 → 오른쪽 위 상태를 눌러 'PC'로
  2) python3 tools/can_sim.py
  3) 열린 레브매치 페이지에서 페달(Space 클러치, J 브레이크, K 액셀)로 조작
     → 페이지의 엔진 시뮬레이션 값이 그대로 폰에 감
     '자동 테스트 켜기'를 눌렀을 때만 다운시프트·레드존 자동 시나리오 사용
   슬라이더로 직접 숫자를 넣고 싶으면 http://127.0.0.1:8765/sliders
"""
import json
import shutil
import socket
import subprocess
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import os
PHONE_PORT = 9000
REVMATCH = os.path.join(os.path.dirname(os.path.abspath(__file__)), "revmatch.html")
WEB_PORT = 8765
# 앱 Config.KMH_PER_1000 과 같은 값 (기어 연동·다운시프트 시나리오용)
KMH_PER_1000 = [7.88, 13.29, 20.16, 26.72, 33.53, 41.20]
CLUTCH_BIT_MEANS_PRESSED = True
AMBIENT_HPA = 1013.0

lock = threading.Lock()
state = {
    "rpm": 850.0, "speed": 0.0, "gear": 0, "link": True,
    "clutch": False, "brake": 0.0, "throttle": 0.0,
    "coolant": 88.0, "oil": 95.0, "boost": -0.4, "lat": 0.0, "lon": 0.0,
    "pause": False, "connected": False, "scenario": "", "auto": False,
}
PAGE_KEYS = ("rpm", "speed", "gear", "clutch", "brake", "throttle", "boost")


# ---------------- CAN 인코딩 (DBC little-endian) ----------------
def put(d, start, length, v):
    raw = int.from_bytes(bytes(d), "little")
    mask = ((1 << length) - 1) << start
    raw = (raw & ~mask) | ((int(v) << start) & mask)
    d[:] = raw.to_bytes(8, "little")


def clamp(v, lo, hi):
    return max(lo, min(hi, v))


def frame(can_id, d):
    return bytes([can_id & 0xFF, (can_id >> 8) & 0xFF, 8]) + bytes(d)


def f316(s):
    d = bytearray(8)
    put(d, 16, 16, clamp(round(s["rpm"] / 0.25), 0, 65535))
    put(d, 48, 8, clamp(round(s["speed"]), 0, 254))
    return frame(0x316, d)


def f329(s):
    d = bytearray(8)
    put(d, 8, 8, clamp(round((s["coolant"] + 48) / 0.75), 0, 255))
    put(d, 31, 1, 1 if s["clutch"] == CLUTCH_BIT_MEANS_PRESSED else 0)
    put(d, 32, 2, 1 if s["brake"] > 2 else 0)
    put(d, 48, 8, clamp(round(s["throttle"] / 0.3906), 0, 255))
    return frame(0x329, d)


def f220(s):
    d = bytearray(8)
    put(d, 0, 11, clamp(round((s["lat"] * 9.81 + 10.23) / 0.01), 0, 2047))
    put(d, 13, 11, clamp(round((s["lon"] * 9.81 + 10.23) / 0.01), 0, 2047))
    put(d, 26, 12, clamp(round(s["brake"] / 0.1), 0, 4095))
    return frame(0x220, d)


def f492(s):
    d = bytearray(8)
    put(d, 20, 12, clamp(round((s["boost"] * 1000 + AMBIENT_HPA) / 1.322), 0, 4095))
    put(d, 32, 8, clamp(round((s["oil"] + 40) / 0.75), 0, 255))
    return frame(0x492, d)


# ---------------- 폰으로 전송 (100Hz) ----------------
def sender():
    tick = 0
    sock = None
    while True:
        if sock is None:
            try:
                sock = socket.create_connection(("127.0.0.1", PHONE_PORT), timeout=1)
                sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                with lock:
                    state["connected"] = True
            except OSError:
                with lock:
                    state["connected"] = False
                # adb를 다시 시작하거나 폰을 다시 꽂으면 포워딩이 풀림 → 계속 다시 걸어 줌
                adb_forward(quiet=True)
                time.sleep(1)
                continue
        with lock:
            s = dict(state)
            if s["link"] and s["gear"] > 0 and not s["clutch"] and not s["scenario"]:
                state["rpm"] = s["rpm"] = max(850.0, s["speed"] / KMH_PER_1000[s["gear"] - 1] * 1000)
        if not s["pause"]:
            pkt = f316(s) + f329(s)
            if tick % 2 == 0:
                pkt += f220(s)
            if tick % 10 == 0:
                pkt += f492(s)
            try:
                sock.sendall(pkt)
            except OSError:
                sock.close()
                sock = None
                with lock:
                    state["connected"] = False
        tick += 1
        time.sleep(0.01)


# ---------------- 시나리오 ----------------
def ramp(key, to, ms):
    with lock:
        start = state[key]
    steps = max(1, ms // 10)
    for i in range(1, steps + 1):
        with lock:
            state[key] = start + (to - start) * i / steps
        time.sleep(0.01)


def downshift(error):
    with lock:
        g, spd = state["gear"], state["speed"]
    if g < 2 or spd < 10:
        return
    with lock:
        state["scenario"] = "downshift"
        state["brake"] = max(state["brake"], 40)
        state["lon"] = -0.6
        state["throttle"] = 0
    # 한 단 내렸을 때 6,000rpm을 넘으면 먼저 감속 (목표 약 4,500rpm 되는 속도까지)
    if spd / KMH_PER_1000[g - 2] * 1000 > 6000:
        safe = 4.5 * KMH_PER_1000[g - 2]
        steps = 80
        for i in range(1, steps + 1):
            with lock:
                state["speed"] = spd + (safe - spd) * i / steps
                state["rpm"] = max(850.0, state["speed"] / KMH_PER_1000[g - 1] * 1000)
            time.sleep(0.01)
        spd = safe
    target = spd / KMH_PER_1000[g - 2] * 1000
    time.sleep(0.4)
    with lock:
        state["clutch"] = True
        state["throttle"] = 45
    ramp("rpm", target + error, 200)
    with lock:
        state["throttle"] = 5
    time.sleep(0.2)
    with lock:
        state["clutch"] = False
        state["gear"] = g - 1
        state["throttle"] = 0
    ramp("rpm", target, 150)
    time.sleep(0.6)
    with lock:
        state["brake"] = 0
        state["lon"] = 0
        state["scenario"] = ""


def redline_sweep():
    with lock:
        state["scenario"] = "redline"
        state["throttle"] = 100
        state["boost"] = 1.1
    ramp("rpm", 7000, 1200)
    time.sleep(0.3)
    with lock:
        state["throttle"] = 0
        state["boost"] = -0.4
    ramp("rpm", 4500, 400)
    with lock:
        state["scenario"] = ""


def run_action(name, arg):
    if name == "downshift":
        threading.Thread(target=downshift, args=(float(arg),), daemon=True).start()
    elif name == "redline":
        threading.Thread(target=redline_sweep, daemon=True).start()


# ---------------- 웹 UI ----------------
PAGE = r"""<!doctype html><html lang="ko"><head><meta charset="utf-8">
<title>CAN 시뮬레이터</title>
<style>
body{font-family:-apple-system,sans-serif;background:#0b0d0f;color:#e9edf0;margin:0;padding:20px;max-width:760px}
h1{font-size:20px;margin:0 0 4px}.sub{color:#8d98a3;font-size:13px;margin-bottom:16px}
.row{display:grid;grid-template-columns:120px 1fr 80px;align-items:center;gap:12px;margin:8px 0}
.row label{color:#8d98a3;font-size:14px}.row output{text-align:right;font-variant-numeric:tabular-nums}
input[type=range]{width:100%}.box{background:#14181c;border-radius:12px;padding:14px 16px;margin:12px 0}
button{background:#e9edf0;color:#0b0d0f;border:0;border-radius:8px;padding:10px 14px;font-size:14px;font-weight:600;cursor:pointer;margin:4px 6px 4px 0}
button.ghost{background:#2a3138;color:#e9edf0}.st{font-size:14px}.ok{color:#34d399}.bad{color:#ff6b5f}
.chk{display:flex;gap:18px;flex-wrap:wrap;font-size:14px}kbd{background:#2a3138;border-radius:4px;padding:1px 6px}
</style></head><body>
<h1>아반떼 게이지 CAN 시뮬레이터</h1>
<div class="sub">테스트용 · 폰 앱으로만 보냄 · <kbd>스페이스</kbd> 누르고 있으면 클러치</div>
<div class="box st">폰 연결: <b id="conn">-</b> <span id="scen" style="color:#ffb020"></span></div>

<div class="box">
<div class="row"><label>기어</label><select id="gear"><option value="0">N</option><option>1</option><option>2</option><option>3</option><option>4</option><option>5</option><option>6</option></select><span></span></div>
<div class="chk"><label><input type="checkbox" id="link"> 속도에 맞춰 RPM 자동 (기어 연동)</label>
<label><input type="checkbox" id="clutch"> 클러치</label>
<label><input type="checkbox" id="pause"> 신호 끊기</label></div>
<div id="sl"></div>
</div>

<div class="box">
<button onclick="act('downshift', document.getElementById('err').value)">다운시프트 실행</button>
<button class="ghost" onclick="act('redline',0)">레드존 스윕</button>
<div class="row"><label>블리핑 오차</label><input type="range" id="err" min="-600" max="600" step="10" value="-180"><output id="errv">-180</output></div>
<div class="sub" style="margin:0">현재 기어·속도에서 한 단 내림. 오차 음수 = 블리핑 부족</div>
</div>

<script>
const S=[["rpm","RPM",0,7500,10],["speed","속도 km/h",0,200,1],["throttle","액셀 %",0,100,1],
["brake","브레이크 bar",0,150,1],["coolant","수온 °C",40,130,1],["oil","유온 °C",40,150,1],
["boost","부스트 bar",-0.8,1.5,0.01],["lat","횡G",-1.2,1.2,0.01],["lon","종G",-1.2,1.2,0.01]];
const sl=document.getElementById('sl');let dragging=null;
for(const [k,l,mn,mx,st] of S){const r=document.createElement('div');r.className='row';
r.innerHTML=`<label>${l}</label><input type="range" id="${k}" min="${mn}" max="${mx}" step="${st}"><output id="${k}v"></output>`;sl.appendChild(r);
const i=r.querySelector('input');i.addEventListener('input',()=>{dragging=k;set({[k]:parseFloat(i.value)});show(k,i.value)});
i.addEventListener('change',()=>dragging=null);}
function show(k,v){const o=document.getElementById(k+'v');if(o)o.textContent=(+v).toFixed(Math.abs(v)<10&&v%1?2:0)}
function set(o){fetch('/set',{method:'POST',body:JSON.stringify(o)})}
function act(n,a){fetch('/action',{method:'POST',body:JSON.stringify({name:n,arg:a})})}
for(const id of ['link','clutch','pause'])document.getElementById(id).addEventListener('change',e=>set({[id]:e.target.checked}));
document.getElementById('gear').addEventListener('change',e=>set({gear:parseInt(e.target.value)}));
const err=document.getElementById('err');err.addEventListener('input',()=>document.getElementById('errv').textContent=err.value);
let space=false;addEventListener('keydown',e=>{if(e.code==='Space'&&!space){space=true;set({clutch:true});e.preventDefault()}});
addEventListener('keyup',e=>{if(e.code==='Space'){space=false;set({clutch:false})}});
async function poll(){try{const s=await (await fetch('/state')).json();
for(const [k] of S){if(k!==dragging){document.getElementById(k).value=s[k];show(k,s[k])}}
for(const id of ['link','clutch','pause'])document.getElementById(id).checked=s[id];
document.getElementById('gear').value=s.gear;
const c=document.getElementById('conn');c.textContent=s.connected?'연결됨':'안 됨 (앱을 PC 모드로, adb 연결 확인)';c.className=s.connected?'ok':'bad';
document.getElementById('scen').textContent=s.scenario?'· 시나리오 실행 중':'';}catch(e){}setTimeout(poll,100)}
poll();
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def _send(self, code, body, ctype):
        b = body.encode() if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(b)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(b)

    def do_GET(self):
        if self.path == "/state":
            with lock:
                self._send(200, json.dumps(state), "application/json")
        elif self.path.startswith("/sliders"):
            self._send(200, PAGE, "text/html; charset=utf-8")
        else:
            # 기본 화면 = 레브매치 페이지
            try:
                with open(REVMATCH, "rb") as f:
                    self._send(200, f.read(), "text/html; charset=utf-8")
            except OSError:
                self._send(404, "tools/revmatch.html 없음", "text/plain; charset=utf-8")

    def do_POST(self):
        n = int(self.headers.get("Content-Length", 0))
        data = json.loads(self.rfile.read(n) or b"{}")
        if self.path == "/set":
            with lock:
                for k, v in data.items():
                    if k in state and k not in ("connected", "scenario"):
                        state[k] = type(state[k])(v)
        elif self.path == "/page":
            # 레브매치 페이지의 페달·엔진 값. 자동 테스트 중이면 무시
            with lock:
                if not state["auto"] and not state["scenario"]:
                    state["link"] = False
                    for k in PAGE_KEYS:
                        if k in data:
                            state[k] = type(state[k])(data[k])
        elif self.path == "/mode":
            with lock:
                state["auto"] = bool(data.get("auto"))
                state["link"] = state["auto"]
        elif self.path == "/action":
            run_action(data.get("name"), data.get("arg", 0))
        self._send(200, "{}", "application/json")


def adb_forward(quiet=False):
    adb = shutil.which("adb")
    if not adb:
        if not quiet:
            print("adb를 못 찾음. 직접 실행: adb forward tcp:9000 tcp:9000")
        return False
    r = subprocess.run([adb, "forward", f"tcp:{PHONE_PORT}", f"tcp:{PHONE_PORT}"],
                       capture_output=True, text=True)
    if not quiet:
        print("adb forward:", "OK" if r.returncode == 0 else r.stderr.strip())
    return r.returncode == 0


def main():
    adb_forward()
    server = open_server()
    threading.Thread(target=sender, daemon=True).start()
    url = f"http://127.0.0.1:{WEB_PORT}/"
    print("레브매치 페이지:", url)
    print("슬라이더 화면:", url + "sliders", "(끄려면 Ctrl+C)")
    try:
        webbrowser.open(url)
    except Exception:
        pass
    server.serve_forever()


def open_server():
    """예전에 켜 둔 시뮬레이터가 포트를 잡고 있으면 끄고 새로 띄움"""
    for attempt in range(2):
        try:
            return ThreadingHTTPServer(("127.0.0.1", WEB_PORT), Handler)
        except OSError:
            if attempt == 1 or not shutil.which("lsof"):
                raise SystemExit(f"{WEB_PORT}번 포트를 다른 프로그램이 쓰는 중. 예전 시뮬레이터 창을 Ctrl+C로 끄고 다시 실행하세요.")
            pids = subprocess.run(["lsof", "-ti", f"tcp:{WEB_PORT}", "-sTCP:LISTEN"],
                                  capture_output=True, text=True).stdout.split()
            for pid in pids:
                subprocess.run(["kill", pid])
            print("예전 시뮬레이터를 끄고 다시 띄움")
            time.sleep(0.8)


if __name__ == "__main__":
    main()
