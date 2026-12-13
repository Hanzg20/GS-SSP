#!/usr/bin/env python3
"""
serial_tcp_bridge.py -- lets the demo vending tablet reach the YL-MDB232 box over Wi-Fi:
the USB-RS232 adapter stays on this PC, the tablet connects to <this PC's IP>:9200
(staff panel -> box address). Bytes are passed through unchanged (Modbus RTU, transparent),
the same as a serial-to-Wi-Fi module in "transparent / TCP server" mode would do.

  python serial_tcp_bridge.py COM3              # 9600 8N1, TCP 9200
  python serial_tcp_bridge.py COM3 --baud 19200 --port 9200 -v

One client at a time; a new connection replaces the old one.
"""
import argparse
import socket
import threading

import serial  # pyserial


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("com")
    ap.add_argument("--baud", type=int, default=9600)
    ap.add_argument("--port", type=int, default=9200)
    ap.add_argument("-v", "--verbose", action="store_true")
    a = ap.parse_args()

    ser = serial.Serial(a.com, a.baud, timeout=0.02)
    srv = socket.socket()
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("0.0.0.0", a.port))
    srv.listen(1)
    ips = sorted({i[4][0] for i in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET)})
    print(f"{a.com} @ {a.baud} <-> TCP {a.port}; tablet box address: " + " or ".join(f"{ip}:{a.port}" for ip in ips), flush=True)

    current = {"conn": None}
    lock = threading.Lock()

    def serial_to_tcp():
        while True:
            data = ser.read(256)
            if not data:
                continue
            with lock:
                c = current["conn"]
            if a.verbose:
                print("  << box", data.hex(" "), flush=True)
            if c:
                try:
                    c.sendall(data)
                except OSError:
                    pass

    threading.Thread(target=serial_to_tcp, daemon=True).start()

    while True:
        conn, peer = srv.accept()
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        with lock:
            old = current["conn"]
            current["conn"] = conn
        if old:
            try:
                old.close()
            except OSError:
                pass
        print("tablet connected from", peer[0], flush=True)

        def tcp_to_serial(c=conn):
            try:
                while True:
                    data = c.recv(256)
                    if not data:
                        break
                    if a.verbose:
                        print("  >> box", data.hex(" "), flush=True)
                    ser.write(data)
            except OSError:
                pass
            with lock:
                if current["conn"] is c:
                    current["conn"] = None
            print("tablet disconnected", flush=True)

        threading.Thread(target=tcp_to_serial, daemon=True).start()


if __name__ == "__main__":
    main()
