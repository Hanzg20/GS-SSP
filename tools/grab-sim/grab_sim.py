#!/usr/bin/env python3
"""
Aegis Grab cabinet simulator (docs/partner/grab_controller_api.md): plays the open-door fridge's
recognition system over HTTP, so Aegis Grab can be tested on the bench or the emulator. In the
technician panel set the cabinet address to <this PC's IP>:8090 (emulator: 10.0.2.2:8090).
Payments stay real on a terminal (test amounts $0.10 -- give the GRAB test products $0.10 prices).

  python grab_sim.py                         # door opens 2 s after unlock, closes 6 s later, takes COLA x1
  python grab_sim.py --take COLA:2 SAND:1    # what the "customer" takes (SKU:qty)
  python grab_sim.py --unsure SAND           # SAND is recognised but not sure
  python grab_sim.py --never-open            # nobody opens the door (NOT_OPENED after the window)
  python grab_sim.py --no-result             # door closes, recognition never finishes

While it runs, type: take COLA:1 SAND:2 / unsure SAND / sure SAND / notready / ready / quit
"""
import argparse
import json
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

lock = threading.Lock()
cfg = {}
sessions = {}  # id -> dict


def parse_take(items):
    out = {}
    for t in items:
        sku, _, q = t.partition(":")
        out[sku.upper()] = int(q or 1)
    return out


def now_ms():
    return int(time.time() * 1000)


def state_of(s):
    t = now_ms()
    if cfg["never_open"]:
        return "NOT_OPENED" if t > s["open_by_ms"] else "OPENING"
    if t < s["opened_at"]:
        return "OPENING"
    if t < s["closed_at"]:
        return "OPEN"
    if cfg["no_result"] or t < s["closed_at"] + cfg["recognize_s"] * 1000:
        return "RECOGNIZING"
    return "DONE"


def view(s):
    st = state_of(s)
    out = {"session_id": s["id"], "state": st}
    if st in ("OPEN", "RECOGNIZING", "DONE"):
        out["door_open_ms"] = min(now_ms(), s["closed_at"]) - s["opened_at"]
    if st == "DONE":
        out["items"] = [{"sku": k, "quantity": v, "sure": k not in cfg["unsure"]} for k, v in s["take"].items()]
        out["needs_review"] = any(k in cfg["unsure"] for k in s["take"])
        out["media"] = [{"url": f"https://example.invalid/grab/{s['id']}.mp4", "kind": "VIDEO"}]
        if not s.get("told"):
            s["told"] = True
            print(f"  {s['id']}: DONE {out['items']}")
    return out


class H(BaseHTTPRequestHandler):
    def _send(self, code, body):
        data = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *a):
        pass

    def do_GET(self):
        with lock:
            if self.path == "/grab/v1/status":
                busy = any(state_of(s) in ("OPENING", "OPEN") for s in sessions.values())
                return self._send(200, {"ready": cfg["ready"], "door": "OPEN" if busy else "CLOSED",
                                        "locked": not busy, "temp_c": 4.0,
                                        "message": None if cfg["ready"] else "simulated fault"})
            if self.path.startswith("/grab/v1/sessions/"):
                s = sessions.get(self.path.rsplit("/", 1)[1])
                return self._send(200, view(s)) if s else self._send(404, {"message": "unknown session"})
        self._send(404, {"message": "not found"})

    def do_POST(self):
        if self.path != "/grab/v1/sessions":
            return self._send(404, {"message": "not found"})
        req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        sid = req.get("session_id")
        with lock:
            if not sid:
                return self._send(400, {"message": "session_id missing"})
            if sid in sessions:  # the same session asked again: same answer, never a second opening
                return self._send(200, view(sessions[sid]))
            if not cfg["ready"]:
                return self._send(409, {"session_id": sid, "state": "FAILED", "message": "not ready"})
            t = now_ms()
            sessions[sid] = {"id": sid, "open_by_ms": req.get("open_by_ms", t + 30000),
                             "opened_at": t + int(cfg["open_after_s"] * 1000),
                             "closed_at": t + int((cfg["open_after_s"] + cfg["open_for_s"]) * 1000),
                             "take": dict(cfg["take"])}
            print(f"  {sid}: unlocked (max {req.get('max_cents')} cents), will take {cfg['take']}")
            return self._send(200, view(sessions[sid]))


def console():
    while True:
        try:
            parts = input().split()
        except EOFError:
            return
        if not parts:
            continue
        c, args = parts[0].lower(), parts[1:]
        with lock:
            if c == "quit": raise SystemExit
            elif c == "take": cfg["take"] = parse_take(args)
            elif c == "unsure": cfg["unsure"].update(a.upper() for a in args)
            elif c == "sure": cfg["unsure"].difference_update(a.upper() for a in args)
            elif c == "ready": cfg["ready"] = True
            elif c == "notready": cfg["ready"] = False
            else: print("take SKU:qty ... / unsure SKU / sure SKU / ready / notready / quit"); continue
            print(f"  take={cfg['take']} unsure={sorted(cfg['unsure'])} ready={cfg['ready']}")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=8090)
    p.add_argument("--take", nargs="*", default=["COLA:1"])
    p.add_argument("--unsure", nargs="*", default=[])
    p.add_argument("--open-after", type=float, default=2, dest="open_after_s")
    p.add_argument("--open-for", type=float, default=6, dest="open_for_s")
    p.add_argument("--recognize", type=float, default=3, dest="recognize_s")
    p.add_argument("--never-open", action="store_true")
    p.add_argument("--no-result", action="store_true")
    a = p.parse_args()
    cfg.update(ready=True, take=parse_take(a.take), unsure={u.upper() for u in a.unsure},
               open_after_s=a.open_after_s, open_for_s=a.open_for_s, recognize_s=a.recognize_s,
               never_open=a.never_open, no_result=a.no_result)
    srv = ThreadingHTTPServer(("0.0.0.0", a.port), H)
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    print(f"Aegis Grab cabinet simulator on :{a.port}  (terminal: <this PC>:{a.port}; emulator 10.0.2.2:{a.port})")
    try:
        console()
    except (KeyboardInterrupt, SystemExit):
        pass
