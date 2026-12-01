#!/usr/bin/env python3
"""
recv.py — the PC side of E01Link's "传到电脑" (diagnostics over the car's own network).

The head unit has network (TBox RNDIS, or its own hotspot). Instead of exporting diagnostics to a USB stick or
fiddling with adb-over-WiFi, run this on the PC; in the app open 诊断 → 传到电脑. The app finds this PC by UDP
broadcast (or you type the PC's IP once), then:

  * 「上传诊断报告」  POSTs the same report the USB export would write (one file per upload);
  * 「实时日志」      tails the app's own log file and POSTs every new line as it is written (a few lines a second);
                      the lines are printed here and shown in the browser (http://127.0.0.1:8787/).

Only Python 3 standard library; nothing is installed, nothing is sent anywhere else. Files land in ./received
(override with --out). Everything received stays on this PC.

Usage:
  python recv.py                     # HTTP on 8787, discovery on UDP 8788, files in ./received
  python recv.py --port 9000 --discover 9001 --out D:\\diag
  python recv.py --no-discover       # don't answer broadcasts (type the PC IP in the app instead)

As the owner's own server (the app's 「导出到电脑/服务器」 has a server section: URL + token, works over the internet):
  python recv.py --no-discover --token SECRET --out /srv/diag
  python recv.py --no-discover --token SECRET --cert fullchain.pem --key privkey.pem   # HTTPS, e.g. Let's Encrypt
  (run it under systemd / a process supervisor and open the TCP port)
The app POSTs to any path with X-E01Link-Token / X-E01Link-Kind (report|live|note) / X-E01Link-Name / X-E01Link-Session
headers and the raw body; GET <url>/ping must answer 200. With --token every request must carry the token
(header X-E01Link-Token or ?token=). Android 5.1 does not trust Let's Encrypt's root: in the app press
「信任服务器证书」 once (it pins that server's leaf certificate fingerprint).

Networking: the car and this PC must be on the same LAN. Either the PC joins the head unit's hotspot, or both are
on the car's TBox network / a phone hotspot. The PC firewall must allow UDP 8788 and TCP 8787 (Windows asks the
first time; tick both private and public).
"""
import argparse
import datetime
import html
import io
import json
import os
import re
import socket
import ssl
import sys
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

DISCOVER_MAGIC = "E01LINK_DISCOVER"
REPLY_PREFIX = "E01LINK_RECV"
SAFE_NAME = re.compile(r"[^A-Za-z0-9._-]+")
TOKEN = None  # set from --token; every request must present it

state_lock = threading.Lock()
live_sessions = {}  # session id -> {"lines": [...], "name": ..., "last": ts}
uploads = []        # list of dicts {name, size, time, kind}


def now():
    return datetime.datetime.now().strftime("%H:%M:%S")


def safe_name(name, default):
    name = SAFE_NAME.sub("_", os.path.basename(name or ""))[:80]
    return name or default


def tail_lines(session, n):
    with state_lock:
        lines = live_sessions.get(session, {}).get("lines", [])
        return lines[-n:]


class Handler(BaseHTTPRequestHandler):
    server_version = "E01LinkRecv/1.0"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # quieter: our own prints
        pass

    def _body(self):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        max_len = 64 * 1024 * 1024
        if length > max_len:
            self.send_response(413)
            self.send_header("Content-Length", "0")
            self.end_headers()
            return None
        return self.rfile.read(length) if length > 0 else b""

    def _text(self, code, body, content_type="text/plain; charset=utf-8"):
        data = body.encode("utf-8") if isinstance(body, str) else body
        self.send_response(code)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _authorized(self, parsed):
        """With --token: header X-E01Link-Token or ?token= must match (401 otherwise). /ping stays open."""
        if TOKEN is None or urllib.parse.urlsplit(self.path).path.endswith("/ping"):
            return True
        presented = self.headers.get("X-E01Link-Token", "") or urllib.parse.parse_qs(parsed.query).get("token", [""])[0]
        return bool(presented) and presented == TOKEN

    def do_GET(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        if not self._authorized(parsed):
            self._text(401, "token required")
        elif path in ("/", "/index.html"):
            self._text(200, INDEX_HTML, "text/html; charset=utf-8")
        elif path == "/tail":
            query = urllib.parse.parse_qs(parsed.query)
            n = int(query.get("n", ["200"])[0])
            session = query.get("s", [""])[0]
            lines = tail_lines(session or None, n)
            self._text(200, "\n".join(lines), "text/plain; charset=utf-8")
        elif path == "/status":
            with state_lock:
                body = {
                    "uploads": uploads[-50:],
                    "sessions": {k: {"name": v.get("name", ""), "lines": len(v.get("lines", [])), "last": v.get("last", 0)} for k, v in live_sessions.items()},
                    "pc": socket.gethostname(),
                }
            self._text(200, json.dumps(body, ensure_ascii=False, indent=1), "application/json; charset=utf-8")
        elif path.startswith("/files/"):
            name = safe_name(urllib.parse.unquote(path[len("/files/"):]), "")
            full = os.path.join(self.server.out_dir, name)
            if name and os.path.isfile(full):
                with open(full, "rb") as f:
                    self._text(200, f.read(), "text/plain; charset=utf-8")
            else:
                self._text(404, "no such file")
        elif path == "/ping":
            self._text(200, "E01LINK_RECV %s %d\n" % (socket.gethostname(), self.server.server_address[1]))
        else:
            self._text(404, "not found")

    def do_POST(self):
        parsed = urllib.parse.urlsplit(self.path)
        path = parsed.path
        if not self._authorized(parsed):
            self._text(401, "token required")
            return
        query = urllib.parse.parse_qs(parsed.query)
        body = self._body()
        if body is None:
            return
        # The app's server mode (ServerUpload.kt) posts to one URL and says what it is in a header; honour that first.
        kind = self.headers.get("X-E01Link-Kind", "")
        header_query = {}
        if self.headers.get("X-E01Link-Name"):
            header_query["name"] = [self.headers["X-E01Link-Name"]]
        if self.headers.get("X-E01Link-Session"):
            header_query["s"] = [self.headers["X-E01Link-Session"]]
        merged = dict(query)
        merged.update(header_query)
        # header wins over path (the app posts everything to one configured URL)
        if kind in ("report", "live", "note"):
            route = kind
        else:
            route = {"/upload": "report", "/live": "live", "/note": "note"}.get(path, "")
        if kind and not route:
            self._text(400, "unknown X-E01Link-Kind")
        elif route == "report":
            self._upload(body, merged)
        elif route == "live":
            self._live(body, merged)
        elif route == "note":
            self._note(body, query)
        else:
            self._text(404, "not found")

    def _upload(self, body, query):
        name = safe_name(query.get("name", [""])[0], "upload.bin")
        kind = query.get("kind", ["report"])[0]
        stamp = datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
        target = os.path.join(self.server.out_dir, "%s-%s" % (stamp, name))
        with open(target, "wb") as f:
            f.write(body)
        with state_lock:
            uploads.append({"name": "%s-%s" % (stamp, name), "size": len(body), "time": stamp, "kind": kind})
        print("[%s] 上传 %s  %d 字节 → %s" % (now(), kind, len(body), target))
        sys.stdout.flush()
        self._text(200, "OK %s %d\n" % (os.path.basename(target), len(body)))

    def _live(self, body, query):
        session = query.get("s", ["default"])[0][:64]
        text = body.decode("utf-8", "replace")
        with state_lock:
            entry = live_sessions.setdefault(session, {"lines": [], "name": session, "last": 0})
            for line in text.splitlines():
                if line.strip():
                    entry["lines"].append(line)
                    if len(entry["lines"]) > 20000:
                        del entry["lines"][:10000]
                    print("[%s] %s" % (now(), line))
            entry["last"] = time.time()
            count = len(entry["lines"])
        sys.stdout.flush()
        self._text(200, "OK %d\n" % count)

    def _note(self, body, query):
        text = body.decode("utf-8", "replace").strip()
        print("[%s] 车机：%s" % (now(), text))
        sys.stdout.flush()
        self._text(200, "OK\n")


INDEX_HTML = """<!doctype html><html><head><meta charset="utf-8"><title>E01Link 诊断接收</title>
<style>body{background:#111;color:#ddd;font:13px Consolas,monospace;margin:12px}
#log{white-space:pre-wrap;background:#000;padding:8px;height:70vh;overflow:auto;border:1px solid #333}
button{margin:4px 4px 8px 0}</style></head><body>
<h3>E01Link 诊断接收 — <span id="pc"></span></h3>
<div>会话：<select id="sess"></select> 行数 <span id="n"></span> <button onclick="follow=!follow;this.textContent=follow?'暂停滚动':'自动滚动'">自动滚动</button>
<button onclick="fetch('/tail?s='+current()+'&n=100000').then(r=>r.text()).then(t=>{const b=new Blob([t],{type:'text/plain'});const a=document.createElement('a');a.href=URL.createObjectURL(b);a.download='live.txt';a.click()})">下载实时日志</button></div>
<div id="log"></div>
<script>let follow=true,current(){return document.getElementById('sess').value||''}
async function tick(){try{const st=await (await fetch('/status')).json();document.getElementById('pc').textContent=st.pc;
const sel=document.getElementById('sess');const had=current();sel.innerHTML=Object.keys(st.sessions).map(k=>`<option>${k}</option>`).join('')||'<option value=""></option>';
if(had)[...sel.options].some(o=>{if(o.value===had){sel.value=had;return true}});sel.onchange=()=>refresh();
const t=await (await fetch('/tail?n=400&s='+current())).text();const log=document.getElementById('log');log.textContent=t;document.getElementById('n').textContent=t.split('\\n').length;
if(follow)log.scrollTop=log.scrollHeight;
const up=st.uploads.slice().reverse().map(u=>`${u.time} ${u.kind} ${u.size} B <a href="/files/${u.name}">${u.name}</a>`).join('<br>');
document.getElementById('pc').innerHTML=st.pc+'<div style="font-weight:normal;color:#9a9">'+(up||'还没有上传的报告')+'</div>';}catch(e){}} 
function refresh(){tick()} setInterval(tick,1000);tick();</script></body></html>"""


def discovery_loop(port, http_port, out_dir):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    try:
        sock.bind(("", port))
    except OSError as e:
        print("发现服务起不来（UDP %d）：%s；在应用里手填电脑 IP 也行" % (port, e))
        return
    sock.settimeout(1.0)
    reply = ("%s %s %d" % (REPLY_PREFIX, socket.gethostname(), http_port)).encode("utf-8")
    print("发现服务：UDP %d，应答 %r" % (port, reply.decode("utf-8")))
    while True:
        try:
            data, addr = sock.recvfrom(256)
        except socket.timeout:
            continue
        except OSError:
            break
        text = data.decode("utf-8", "replace").strip()
        if text.startswith(DISCOVER_MAGIC):
            try:
                sock.sendto(reply, addr)
            except OSError:
                pass
            print("[%s] 车机 %s:%d 在找电脑 → 应答 %r" % (now(), addr[0], addr[1], reply.decode("utf-8")))
            sys.stdout.flush()


def local_addresses():
    out = []
    try:
        host = socket.gethostname()
        for info in socket.getaddrinfo(host, None, socket.AF_INET):
            ip = info[4][0]
            if ip not in out:
                out.append(ip)
    except OSError:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 53))
        ip = s.getsockname()[0]
        s.close()
        if ip not in out:
            out.insert(0, ip)
    except OSError:
        pass
    return out


class Server(ThreadingHTTPServer):
    daemon_threads = True
    # On Windows SO_REUSEADDR lets a second copy bind the same port silently and the first one keeps the connections;
    # there we want a loud "address already in use" instead.
    allow_reuse_address = os.name != "nt"


def main():
    parser = argparse.ArgumentParser(description="E01Link 诊断接收（电脑端）")
    parser.add_argument("--port", type=int, default=8787, help="HTTP 端口（应用连这个）")
    parser.add_argument("--discover", type=int, default=8788, help="UDP 发现端口；应用往这里广播")
    parser.add_argument("--no-discover", action="store_true", help="不回应广播")
    parser.add_argument("--out", default="received", help="收到的文件放哪")
    parser.add_argument("--token", default=None, help="当服务器用时：口令（应用里填一样的）；不带 = 不校验")
    parser.add_argument("--token-file", default=None, help="口令从文件读（一行；systemd 用，口令不进命令行）")
    parser.add_argument("--cert", default=None, help="HTTPS 证书（PEM，如 Let's Encrypt 的 fullchain.pem）")
    parser.add_argument("--key", default=None, help="HTTPS 私钥（PEM）")
    args = parser.parse_args()
    global TOKEN
    TOKEN = args.token
    if args.token_file:
        with open(args.token_file, encoding="utf-8") as f:
            TOKEN = f.read().strip()

    out_dir = os.path.abspath(args.out)
    os.makedirs(out_dir, exist_ok=True)
    try:
        server = Server(("0.0.0.0", args.port), Handler)
    except OSError as e:
        print("端口 %d 占用（是不是已经开着一个 recv.py？）：%s" % (args.port, e))
        sys.stdout.flush()
        return 2
    server.out_dir = out_dir
    scheme = "http"
    if args.cert and args.key:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(args.cert, args.key)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
        scheme = "https"
    elif args.cert or args.key:
        print("--cert 和 --key 要一起给")
        return 2

    print("E01Link 诊断接收已启动")
    print("  %s   : %s://127.0.0.1:%d/   （浏览器里看实时日志和收到的报告）" % (scheme.upper(), scheme, args.port))
    for ip in local_addresses():
        print("  车机填 : %s://%s:%d/upload%s" % (scheme, ip, args.port, "（口令 %s）" % args.token if args.token else ""))
    print("  文件   : %s" % out_dir)
    print("  等车机连上来（应用：诊断 → 导出到电脑/服务器）。Ctrl+C 退出。")
    sys.stdout.flush()

    if not args.no_discover:
        threading.Thread(target=discovery_loop, args=(args.discover, args.port, out_dir), daemon=True).start()
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n退出")
    finally:
        server.server_close()


if __name__ == "__main__":
    sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
    main()
