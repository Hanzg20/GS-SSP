#!/usr/bin/env python3
"""
mdb232_box_sim.py -- stands in for the YL-MDB232 box (and the card reader behind it) over TCP,
so the demo vending app (app/demo-vmc) can be built and shown on an emulator with no hardware.
No money anywhere: the "approval" here is this script's, not a bank's.

  python mdb232_box_sim.py                 # listen on 9200; a vend request is approved after 3 s
  python mdb232_box_sim.py --decline       # a card is read, then turned down (1 -> back to 0)
  python mdb232_box_sim.py --walk-away     # nobody ever taps (the app times out)
  python mdb232_box_sim.py --approve-after 6 --level 2 --reader-fault
  python mdb232_box_sim.py --level 1       # L1/L2 reader: the customer taps BEFORE the price is sent --
                                           # create a file named "tap" next to this script to tap a card
  python mdb232_box_sim.py --late-approve  # a cancelled sale is still approved 1 s later (the app must refuse it again)

In the app: staff panel (5 taps on the logo) -> box address 10.0.2.2:9200 (emulator) -> Apply.
"""
import argparse
import os
import socket
import threading
import time


def crc16(data: bytes) -> bytes:
    c = 0xFFFF
    for b in data:
        c ^= b
        for _ in range(8):
            c = (c >> 1) ^ 0xA001 if c & 1 else c >> 1
    return bytes([c & 0xFF, c >> 8])


TAP_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "tap")


class BoxState:
    def __init__(self, a):
        self.a = a
        self.card = 0
        self.vend_at = None
        self.late_at = None
        self.lock = threading.Lock()

    def tick(self):
        if os.path.exists(TAP_FILE):
            os.remove(TAP_FILE)
            if self.card == 0:
                print("  card tapped (card presented)")
                self.card = 1
        if self.late_at is not None and time.time() >= self.late_at:
            print("  LATE APPROVAL after the cancel")
            self.card, self.late_at = 2, None
        if self.vend_at is not None and not self.a.walk_away:
            dt = time.time() - self.vend_at
            if dt >= self.a.approve_after and self.a.decline:
                if self.card != 0:
                    print("  card DECLINED (back to idle)")
                self.card = 0
            elif dt >= self.a.approve_after:
                self.card = 2
            elif dt >= self.a.approve_after / 2 and self.card == 0:
                self.card = 1

    def status(self):
        xx = 0x04 if self.a.reader_fault else 0
        return (xx << 8) | self.card

    def regs(self, addr, n):
        table = {0x0000: self.status(), 0x0001: 0, 0x0002: 0, 0x00F5: (3 << 8) | self.a.level, 0x00F7: 0, 0x0009: 0, 0x000A: 0}
        return [table.get(addr + i, 0) for i in range(n)]

    def handle(self, f: bytes) -> bytes:
        fn = f[1]
        addr = (f[2] << 8) | f[3]
        with self.lock:
            self.tick()
            if fn == 3:
                n = (f[4] << 8) | f[5]
                data = b"".join(v.to_bytes(2, "big") for v in self.regs(addr, n))
                body = bytes([1, 3, len(data)]) + data
                return body + crc16(body)
            if fn == 6:
                v = (f[4] << 8) | f[5]
                if addr == 0x0008:
                    print("  reset: payment devices enabled")
                    self.card, self.vend_at = 0, None
                elif addr == 0x0005:
                    print("  VEND", "SUCCESS (money kept)" if v else "FAILURE (reader refunds)")
                    if not v and self.a.late_approve and self.vend_at is not None and self.card != 2:
                        self.late_at = time.time() + 1.0
                    self.card, self.vend_at = 0, None
                return f[:8]
            if fn == 0x10:
                slot = (f[7] << 8) | f[8]
                price = (f[9] << 8) | f[10]
                print(f"  VEND REQUEST item {slot} price {price / 100:.2f}" + ("  (will decline)" if self.a.decline else "  (nobody taps)" if self.a.walk_away else ""))
                # L1/L2: the card was presented first and stays presented while the reader authorises
                self.card, self.vend_at = (1 if self.a.level < 3 and self.card == 1 else 0), time.time()
                body = bytes([1, 0x10, 0, 3, 0, 2])
                return body + crc16(body)
        body = bytes([1, fn | 0x80, 1])
        return body + crc16(body)


def frame_len(buf: bytes):
    if len(buf) < 2:
        return None
    if buf[1] == 0x10:
        return 9 + buf[6] if len(buf) >= 7 else None
    return 8


def serve(conn, st):
    buf = b""
    conn.settimeout(15)  # the real box gives up after 10 s of silence
    try:
        while True:
            chunk = conn.recv(256)
            if not chunk:
                return
            buf += chunk
            while (n := frame_len(buf)) and len(buf) >= n:
                f, buf = buf[:n], buf[n:]
                if crc16(f[:-2]) != f[-2:]:
                    print("  bad CRC", f.hex(" "))
                    continue
                conn.sendall(st.handle(f))
    except (socket.timeout, ConnectionError):
        pass
    finally:
        conn.close()
        print("app disconnected")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", type=int, default=9200)
    ap.add_argument("--approve-after", type=float, default=3.0)
    ap.add_argument("--decline", action="store_true")
    ap.add_argument("--walk-away", action="store_true")
    ap.add_argument("--level", type=int, default=3, choices=[1, 2, 3])
    ap.add_argument("--reader-fault", action="store_true")
    ap.add_argument("--late-approve", action="store_true")
    a = ap.parse_args()
    st = BoxState(a)
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", a.port))
    srv.listen(1)
    print(f"box simulator on {a.port}")
    while True:
        conn, peer = srv.accept()
        print("app connected from", peer[0])
        threading.Thread(target=serve, args=(conn, st), daemon=True).start()


if __name__ == "__main__":
    main()
