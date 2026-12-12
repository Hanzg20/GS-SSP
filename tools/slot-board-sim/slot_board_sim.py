#!/usr/bin/env python3
"""
GS-SLOT v1 slot driver board simulator (docs/partner/gs_slot_board_protocol.md).

Plays our own machine's slot (motor) driver board over TCP, so Aegis Flex can be tested on the
bench or the emulator: in the technician panel set the controller to  board://<this PC's IP>:9100
(emulator: board://10.0.2.2:9100). Payments stay real (test amounts $0.10).

  python slot_board_sim.py                      # every slot drops one item after 2 s
  python slot_board_sim.py --jam A1 --nodrop B2 # A1 motor jams, B2 turns but drops nothing
  python slot_board_sim.py --double C1 --door   # C1 drops two; the service door is open (not ready)
  python slot_board_sim.py --silent-result A3   # A3 is accepted but never reports a result

Type at the prompt while it runs: ready / notready / door / closed / jam A1 / ok A1 / temp 5 / quit
"""
import argparse
import socket
import threading
import time

FRAME = 12
START = 0xA5
STATUS, VEND, RESULT = 0x01, 0x02, 0x03
OK, MOTOR, NO_DROP, TIMEOUT, BAD_SLOT = 0, 1, 2, 3, 4


def crc16(data: bytes) -> int:
    crc = 0xFFFF
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if crc & 1 else crc >> 1
    return crc


def frame(cmd: int, seq: int, *data: int) -> bytes:
    f = bytearray(FRAME)
    f[0], f[1], f[2] = START, cmd & 0xFF, seq & 0xFF
    for i, d in enumerate(data):
        f[3 + i] = d & 0xFF
    c = crc16(bytes(f[:10]))
    f[10], f[11] = c & 0xFF, c >> 8
    return bytes(f)


def slot_name(n: int) -> str:
    return f"{chr(ord('A') + n // 100 - 1)}{n % 100}" if n >= 100 else str(n)


class Board:
    def __init__(self, a):
        self.ready = True
        self.door = a.door
        self.temp = a.temp
        self.behaviour = {}
        for s in a.jam: self.behaviour[s.upper()] = "jam"
        for s in a.nodrop: self.behaviour[s.upper()] = "nodrop"
        for s in a.double: self.behaviour[s.upper()] = "double"
        for s in a.silent_result: self.behaviour[s.upper()] = "silent"
        self.motor_s = a.motor
        self.orders = {}  # seq -> dict(slot, state, result, drops, done_at, behaviour)
        self.busy_until = 0.0
        self.lock = threading.Lock()

    def handle(self, req: bytes):
        if len(req) != FRAME or req[0] != START:
            return None
        if crc16(req[:10]) != req[10] | (req[11] << 8):
            print("  bad CRC, ignored")
            return None
        cmd, seq, d = req[1], req[2], req[3:10]
        with self.lock:
            now = time.time()
            if cmd == STATUS:
                flags = (1 if self.ready else 0) | (2 if self.door else 0) | (4 if now < self.busy_until else 0)
                last = self.orders.get(max(self.orders, key=lambda k: self.orders[k]["at"])) if self.orders else None
                return frame(cmd | 0x80, seq, flags, self.temp & 0xFF,
                             last["seq"] if last else 0, self._state(last, now) if last else 0,
                             last["result"] if last else 0, last["drops"] if last else 0)
            if cmd == VEND:
                slot = (d[0] << 8) | d[1]
                name = slot_name(slot)
                if seq in self.orders:  # the same order asked again: answer, never vend twice
                    print(f"  VEND {name} seq {seq} repeated -> same order")
                    return frame(cmd | 0x80, seq, 0)
                if self.door:
                    print(f"  VEND {name}: door open -> refused"); return frame(cmd | 0x80, seq, 3)
                if now < self.busy_until:
                    print(f"  VEND {name}: busy -> refused"); return frame(cmd | 0x80, seq, 1)
                if slot == 0 or slot % 100 == 0:
                    print(f"  VEND {name}: no such slot"); return frame(cmd | 0x80, seq, 2)
                b = self.behaviour.get(name, "ok")
                self.busy_until = now + self.motor_s
                result, drops = {"jam": (MOTOR, 0), "nodrop": (NO_DROP, 0), "double": (OK, 2)}.get(b, (OK, 1))
                self.orders[seq] = dict(seq=seq, slot=name, at=now, done_at=now + self.motor_s,
                                        result=result, drops=drops, behaviour=b)
                print(f"  VEND {name} seq {seq} accepted ({b})")
                return frame(cmd | 0x80, seq, 0)
            if cmd == RESULT:
                q = d[0]
                o = self.orders.get(q)
                if o is None:
                    return frame(cmd | 0x80, seq, q, 0)
                if o["behaviour"] == "silent":
                    return None
                st = self._state(o, now)
                if st == 2 and not o.get("told"):
                    o["told"] = True
                    print(f"  RESULT {o['slot']} seq {q}: result {o['result']} drops {o['drops']}")
                return frame(cmd | 0x80, seq, q, st, o["result"] if st == 2 else 0, o["drops"] if st == 2 else 0)
        return None

    @staticmethod
    def _state(o, now):
        return 2 if now >= o["done_at"] else 1


def serve(board: Board, port: int):
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", port))
    srv.listen(1)
    print(f"GS-SLOT v1 board simulator on TCP :{port}  (terminal: board://<this PC>:{port})")
    while True:
        conn, addr = srv.accept()
        print(f"terminal connected from {addr[0]}")
        threading.Thread(target=client, args=(board, conn), daemon=True).start()


def client(board: Board, conn: socket.socket):
    buf = b""
    with conn:
        while True:
            try:
                data = conn.recv(256)
            except OSError:
                break
            if not data:
                break
            buf += data
            while len(buf) >= FRAME:
                i = buf.find(bytes([START]))
                if i < 0:
                    buf = b""; break
                buf = buf[i:]
                if len(buf) < FRAME:
                    break
                req, buf = buf[:FRAME], buf[FRAME:]
                reply = board.handle(req)
                if reply:
                    conn.sendall(reply)
    print("terminal disconnected")


def console(board: Board):
    while True:
        try:
            line = input().strip().split()
        except EOFError:
            return
        if not line:
            continue
        c = line[0].lower()
        with board.lock:
            if c == "quit": raise SystemExit
            elif c == "ready": board.ready = True
            elif c == "notready": board.ready = False
            elif c == "door": board.door = True
            elif c == "closed": board.door = False
            elif c == "temp" and len(line) > 1: board.temp = int(line[1])
            elif c in ("jam", "nodrop", "double", "silent") and len(line) > 1: board.behaviour[line[1].upper()] = c
            elif c == "ok" and len(line) > 1: board.behaviour.pop(line[1].upper(), None)
            else: print("ready / notready / door / closed / temp N / jam|nodrop|double|silent SLOT / ok SLOT / quit"); continue
        print(f"  ready={board.ready} door={board.door} temp={board.temp} slots={board.behaviour}")


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--port", type=int, default=9100)
    p.add_argument("--motor", type=float, default=2.0, help="seconds a vend takes")
    p.add_argument("--temp", type=int, default=4, help="cabinet temperature, 127 = no probe")
    p.add_argument("--door", action="store_true", help="service door open (not ready)")
    p.add_argument("--jam", nargs="*", default=[])
    p.add_argument("--nodrop", nargs="*", default=[])
    p.add_argument("--double", nargs="*", default=[])
    p.add_argument("--silent-result", nargs="*", default=[])
    b = Board(p.parse_args())
    threading.Thread(target=serve, args=(b, p.parse_args().port), daemon=True).start()
    try:
        console(b)
    except (KeyboardInterrupt, SystemExit):
        pass
