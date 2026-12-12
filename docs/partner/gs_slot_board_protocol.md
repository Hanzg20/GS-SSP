# GS-SLOT v1 — slot driver board protocol (GoldSky Aegis)

Status: **v1, 2026-12-12.** Implemented on the terminal (Aegis Flex, `SlotBoardController`, unit-tested) and
by the bench simulator `tools/slot-board-sim`. Not yet run on a real board. For board makers: implement
this, or send us your own protocol and we write an adapter (the terminal keeps the protocol behind one class).

The GoldSky Aegis terminal (WizarPOS Q3mini) is the vending machine's brain: the customer picks and pays on
the terminal, the terminal tells the board which slot to turn, and the board reports whether the drop
sensor saw the item fall. **Only a confirmed drop keeps the customer's money.**

## 1. Link

- RS232 (or RS485 half duplex), **9600 8N1** by default (the terminal can be set to another baud).
- Or TCP (a serial server, port 9100 by default): the same frames on a stream.
- Request / reply: only the terminal speaks first; the board answers each request within **200 ms**.
- The terminal asks again (same frame, same seq) when no valid reply came within 1 s.

## 2. Frame (12 bytes, both ways)

| Byte | Field |
|---|---|
| 0 | `0xA5` start |
| 1 | command; a reply carries command `| 0x80` |
| 2 | seq (1–255), echoed in the reply |
| 3–9 | data d0…d6 (unused = 0) |
| 10–11 | CRC-16/MODBUS of bytes 0–9, low byte first |

A frame with a bad CRC is ignored (no reply).

## 3. Commands

### 0x01 STATUS — every 10 s, and before a sale

Reply d0 flags: bit0 ready to vend, bit1 service door open, bit2 busy (a motor turning).
d1 cabinet temperature, signed °C (`0x7F` = no probe). d2 seq of the last VEND, d3 its state, d4 its result,
d5 its drop count (as in RESULT) — the terminal reads these after a restart.

Not ready or door open → the terminal shows "not available" and sells nothing.

### 0x02 VEND — turn one slot for one item

Request d0–d1 slot number (big endian), d2 motor timeout in seconds (default 15).

Slot numbers: as set in GoldSky Cael per product (`attributes.slot`): a plain number (`12`) or a row letter
+ column (`A1` = 101, `B10` = 210: row A = 1, × 100).

Reply d0: `0` accepted, `1` busy, `2` no such slot, `3` service door open, `4` slot marked faulty by the board.

**Idempotent by seq**: a VEND whose seq equals the last accepted VEND's is the same order — answer it
again, never turn the motor a second time. (The terminal repeats a VEND when the reply was lost.)

### 0x03 RESULT — how a VEND went (polled every 300 ms)

Request d0 = the VEND's seq. Reply d0 that seq, d1 state (`0` unknown seq, `1` running, `2` done),
d2 result (`0` OK, `1` motor jam / no rotation, `2` motor turned but nothing dropped, `3` motor timeout,
`4` no such slot), d3 items the drop sensor counted.

**Result OK requires the drop sensor.** Report OK with d3 ≥ 1 only when the sensor saw the item; a
completed rotation with no drop is result `2`.

## 4. What the terminal does with it

| Board says | Terminal |
|---|---|
| OK, 1 drop | sale kept |
| OK, 2+ drops | sale kept for one, `VEND_EXTRA_DROP` warning |
| jam / no drop / timeout / no slot | slot taken out of sale (tile greyed, `VEND_SLOT_FAULT` alert), the product's next slot tried, else money back |
| busy / door open | money back |
| VEND accepted, then no final result within timeout + 5 s | **money back for that item, nothing more vended** (it may have dropped: GoldSky charges less rather than twice) |
| no STATUS answer for 10 min | sales paused, `FLEX_BOARD_OFFLINE` alert |

The technician panel has a slot test (one item, no payment) and "clear faulty slots".

## 5. Questions for board makers

RS232 or RS485, baud; supported slot types (spiral / belt / lift / locker); max motors and matrix; drop
sensor input; a "last order result" query; temperature probe, door switch, lighting; supply voltage and
motor current; over-current / jam detection; certifications (CE / UL / CSA); price, MOQ, lead time, samples.
