#!/usr/bin/env python3
"""
mdb232_vmc.py -- the PC plays the vending machine (VMC) through a YL-MDB232 box
(Shenzhen Yanlong, "YL-MDB232 RS232 通讯协议" V2.4). The box is the MDB master;
the cashless device on its MDB port is our Aegis Vend terminal (e.g. 255).

Wire:  USB-RS232 adapter TXD -> box RXD, adapter RXD -> box TXD, GND -> GND.
Line:  9600 8N1 (box can be set to 19200), Modbus RTU, slave address 1, CRC-16/MODBUS.
The box disables the payment devices when it hears nothing for > 10 s, so every
command here keeps polling.

Read-only (no money, nothing enabled):
  python mdb232_vmc.py COM3 status          # register 0000: device faults / enabled bits / card state
  python mdb232_vmc.py COM3 info            # MDB level (00F5), resolution (00F7), coin/bill codes (0009)
  python mdb232_vmc.py COM3 watch           # poll status every second, print changes
Writes:
  python mdb232_vmc.py COM3 reset           # 06 0008=1: reset box = ENABLE all payment devices
  python mdb232_vmc.py COM3 vend --slot 1 --cents 10 [--result ok|fail|ask]
        # 10 0003: VEND REQUEST slot/price -> wait card state 2 (approved) -> 06 0005: 1 dispensed / 0 failed
  python mdb232_vmc.py selftest             # checks frames against the examples in the box's manual
Live terminals: every card test is $0.10 (--cents 10). Never point this at 253/254.
"""
import argparse
import sys
import time

CARD_STATE = {0: "idle", 1: "card presented", 2: "approved (deducted)", 3: "coin return lever"}


def crc16(data: bytes) -> bytes:
    c = 0xFFFF
    for b in data:
        c ^= b
        for _ in range(8):
            c = (c >> 1) ^ 0xA001 if c & 1 else c >> 1
    return bytes([c & 0xFF, c >> 8])


def frame(fn: int, addr: int, payload: bytes) -> bytes:
    body = bytes([1, fn, addr >> 8, addr & 0xFF]) + payload
    return body + crc16(body)


def read_regs(addr, n):
    return frame(3, addr, bytes([n >> 8, n & 0xFF]))


def write_reg(addr, value):
    return frame(6, addr, bytes([value >> 8, value & 0xFF]))


def write_regs(addr, values):
    p = bytes([0, len(values), 2 * len(values)])
    for v in values:
        p += bytes([v >> 8, v & 0xFF])
    return frame(0x10, addr, p)


class Box:
    def __init__(self, port, baud, verbose):
        import serial  # pyserial
        self.s = serial.Serial(port, baud, timeout=0.05)
        self.verbose = verbose

    def xfer(self, req: bytes, timeout=1.0) -> bytes:
        self.s.reset_input_buffer()
        self.s.write(req)
        buf = b""
        end = time.time() + timeout
        while time.time() < end:
            buf += self.s.read(64)
            if len(buf) >= 5 and self._complete(req, buf):
                break
        if self.verbose:
            print("  >>", req.hex(" "), "\n  <<", buf.hex(" ") or "(nothing)")
        if not buf:
            raise IOError("no answer from the box (power? TXD/RXD crossed? baud?)")
        if crc16(buf[:-2]) != buf[-2:]:
            raise IOError("bad CRC in answer " + buf.hex(" "))
        if buf[1] & 0x80:
            raise IOError("box refused (exception answer) " + buf.hex(" "))
        return buf

    @staticmethod
    def _complete(req, buf):
        if buf[1] & 0x80:
            return len(buf) >= 5
        if req[1] == 3:
            return len(buf) >= 3 and len(buf) >= 5 + buf[2]
        return len(buf) >= 8  # 06 / 10 echo

    def regs(self, addr, n):
        r = self.xfer(read_regs(addr, n))
        d = r[3:3 + r[2]]
        return [(d[i] << 8) | d[i + 1] for i in range(0, len(d), 2)]

    def status(self):
        return self.regs(0x0000, 1)[0]


def describe(st):
    xx, yy = st >> 8, st & 0xFF
    faults = [n for b, n in [(0, "coin"), (1, "bill"), (2, "CARD READER"), (3, "changer")] if xx >> b & 1]
    disabled = [n for b, n in [(4, "coin"), (5, "bill"), (6, "card reader"), (7, "pulse")] if xx >> b & 1]
    return (f"faults: {', '.join(faults) or 'none'} | disabled: {', '.join(disabled) or 'none'} | "
            f"card: {CARD_STATE.get(yy, yy)}")


def cmd_vend(box, slot, cents, result, timeout):
    lv = box.regs(0x00F5, 1)[0]
    box_level, reader_level = lv >> 8, lv & 0xFF
    print(f"MDB level box L{box_level}, reader L{reader_level}")
    if reader_level in (1, 2):
        print("L1/L2 reader: present the card first, waiting for 'card presented'...")
        t0 = time.time()
        while box.status() & 0xFF != 1:
            if time.time() - t0 > timeout:
                print("no card within", timeout, "s")
                return 1
            time.sleep(0.5)
    print(f"VEND REQUEST slot {slot}, {cents / 100:.2f}")
    box.xfer(write_regs(0x0003, [slot, cents]))
    t0 = time.time()
    last = None
    while True:
        st = box.status()
        if st != last:
            print(f"  {time.time() - t0:5.1f}s  {describe(st)}")
            last = st
        if st & 0xFF == 2:
            break
        if time.time() - t0 > timeout:
            print("not approved within", timeout, "s -- telling the reader the vend failed (nothing dispensed)")
            box.xfer(write_reg(0x0005, 0))
            return 1
        time.sleep(0.3)
    if result == "ask":
        ans = input("Approved. Did the product drop? [y = VEND SUCCESS / n = VEND FAILURE]: ").strip().lower()
        ok = ans.startswith("y")
    else:
        ok = result == "ok"
    box.xfer(write_reg(0x0005, 1 if ok else 0))
    print("sent", "VEND SUCCESS (keep the money)" if ok else "VEND FAILURE (reader must give the money back)")
    for _ in range(10):
        print("  ", describe(box.status()))
        time.sleep(1)
    return 0


def selftest():
    # Frames printed in the manual (with their CRCs).
    cases = [
        (write_reg(0x0008, 1), "010600080001c9c8"),
        (read_regs(0x0000, 1), "010300000001840a"),
        (read_regs(0x0001, 2), "01030001000295cb"),
        (read_regs(0x0000, 2), "010300000002c40b"),
        (write_reg(0x0005, 1), "010600050001580b"),
        (write_reg(0x0005, 0), "01060005000099cb"),
        (write_reg(0x0007, 6), "010600070006b809"),
        (read_regs(0x0006, 1), "010300060001640b"),
        (read_regs(0x00F7, 1), "010300f7000135f8"),
        (read_regs(0x0009, 2), "0103000900021409"),
        (write_reg(0x00F2, 1), "010600f20001e9f9"),
    ]
    bad = 0
    for got, want in cases:
        ok = got.hex() == want
        bad += not ok
        print("OK  " if ok else "BAD ", got.hex(), "" if ok else "want " + want)
    # 10 0003 slot 1 price 100 -- manual shows it without CRC; check the shape.
    f = write_regs(0x0003, [1, 100])
    print("vend frame", f.hex(" "))
    assert f[:11].hex() == "0110000300020400010064"
    return 1 if bad else 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("port", help="COM3, or 'selftest'")
    ap.add_argument("cmd", nargs="?", default="status", choices=["status", "info", "watch", "reset", "vend"])
    ap.add_argument("--baud", type=int, default=9600)
    ap.add_argument("--slot", type=int, default=1)
    ap.add_argument("--cents", type=int, default=10)
    ap.add_argument("--result", choices=["ok", "fail", "ask"], default="ask")
    ap.add_argument("--timeout", type=float, default=60)
    ap.add_argument("-v", "--verbose", action="store_true")
    a = ap.parse_args()
    if a.port == "selftest":
        return selftest()
    if a.cmd == "vend" and a.cents > 100:
        print("refusing: tests are $0.10 (use --cents 10); over $1.00 needs editing the script")
        return 2
    box = Box(a.port, a.baud, a.verbose)
    if a.cmd == "status":
        print(describe(box.status()))
    elif a.cmd == "info":
        lv = box.regs(0x00F5, 1)[0]
        res = box.regs(0x00F7, 1)[0]
        codes = box.regs(0x0009, 2)
        print(f"MDB level: box L{lv >> 8}, reader L{lv & 0xFF}")
        print("resolution:", {0: "0.01", 1: "1", 2: "10", 3: "100"}.get(res, res))
        print(f"coin code {codes[0]:04x}, bill code {codes[1]:04x}")
        print(describe(box.status()))
    elif a.cmd == "watch":
        last = None
        while True:
            st = box.status()
            if st != last:
                print(time.strftime("%H:%M:%S"), describe(st))
                last = st
            time.sleep(1)
    elif a.cmd == "reset":
        box.xfer(write_reg(0x0008, 1))
        print("reset sent (all payment devices enabled)")
        print(describe(box.status()))
    elif a.cmd == "vend":
        return cmd_vend(box, a.slot, a.cents, a.result, a.timeout)
    return 0


if __name__ == "__main__":
    sys.exit(main())
