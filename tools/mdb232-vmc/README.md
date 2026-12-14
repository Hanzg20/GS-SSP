# mdb232-vmc -- playing the vending machine through a YL-MDB232 box

Chain: **VMC** (PC or Android tablet) --RS232--> **YL-MDB232 box** (Shenzhen Yanlong, protocol V2.4 in
`C:\goldsky\info\SSP\Vending`) --MDB--> **card reader** = an Aegis Vend terminal. The reader takes the money;
the VMC only asks (VEND REQUEST slot + price) and reports the drop (VEND SUCCESS / FAILURE).

Box line: Modbus RTU, 9600 8N1, slave 1. It answers only when asked and turns the payment devices off after
10 s without a poll. Wiring (USB-RS232 adapter, CH340T): adapter TXD -> box RXD, adapter RXD -> box TXD, GND -> GND.

| file | what |
|---|---|
| `mdb232_vmc.py` | PC command line: `status` / `info` / `watch` (read only), `reset`, `vend --slot 11 --cents 10`; `selftest` checks frames against the manual |
| `mdb232_box_sim.py` | stands in for the box + reader over TCP 9200 (no money): `--decline` (card read then declined), `--walk-away` (nobody taps), `--approve-after`, `--level`, `--reader-fault`, `--late-approve`; with `--level 1/2` create a file `tap` next to it to tap a card |
| `serial_tcp_bridge.py` | adapter stays on the PC, the tablet reaches the box over Wi-Fi: `python serial_tcp_bridge.py COM3`, tablet box address = `<PC IP>:9200` (same as a serial-to-Wi-Fi module in transparent TCP-server mode) |
| `app/demo-vmc` | the same VMC as a full vending-machine screen on an Android tablet (GoldSky Demo Vending) |

Live tests: every card sale is $0.10 (the app's "test price" switch, on by default). Never 253/254.
