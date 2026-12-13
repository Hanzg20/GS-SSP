# Aegis Grab cabinet API v1 (GoldSky)

Status: **v1, 2026-12-12.** Implemented on the terminal (Aegis Grab, `GrabController.Http`) and by the
bench simulator `tools/grab-sim`. No cabinet maker has run it yet. If your cabinet already has its own
API, send it to us and we write an adapter.

The GoldSky Aegis terminal (WizarPOS Q3mini) takes the payment; your cabinet locks and unlocks the
door and says what was taken. Plain HTTP on the site LAN, JSON in UTF-8, times in ms since the epoch.
Fields we don't know are ignored. An optional token arrives as `Authorization: Bearer <token>`.

## Flow

1. The terminal calls `GET /grab/v1/status` every 10 s. It sells only when `ready`, the door is `CLOSED` and `locked`.
2. Customer taps a card → $15 pre-authorization (fixed for every store) → `POST /grab/v1/sessions`.
3. You unlock. The customer opens the door, takes items, closes it. You lock and recognise.
4. The terminal polls `GET /grab/v1/sessions/{id}` about every 0.7 s until `DONE`.
5. The terminal charges the **sure** lines only (never above the hold); unsure ones go to GoldSky's review.

## Endpoints

### `GET /grab/v1/status`

```json
{ "ready": true, "door": "CLOSED", "locked": true, "temp_c": 4.0, "message": null }
```

### `POST /grab/v1/sessions`

```json
{ "session_id": "GRB-1765550000000", "max_cents": 1500, "currency": "CAD",
  "terminal_sn": "WP...", "open_by_ms": 1765550030000 }
```

Unlock the door until `open_by_ms`. Reply with the session view (below), `state: "OPENING"`, or HTTP 409 with
`state: "FAILED"` and a `message` when you can't open. **Idempotent**: the same `session_id` again
returns the same session and never unlocks a second time. The terminal asks again when an answer is lost.

### `GET /grab/v1/sessions/{id}`

```json
{ "session_id": "GRB-1765550000000", "state": "DONE", "door_open_ms": 8200,
  "items": [ { "sku": "COLA", "product_id": null, "name": "Cola 355 ml", "quantity": 2, "sure": true },
             { "sku": "SAND", "quantity": 1, "sure": false } ],
  "needs_review": true,
  "media": [ { "url": "https://.../GRB-1765550000000.mp4", "kind": "VIDEO" } ],
  "weight_before_g": 18250, "weight_after_g": 17320 }
```

| state | meaning |
|---|---|
| `OPENING` | unlocked, door not opened yet |
| `OPEN` | door open |
| `CLOSED` / `RECOGNIZING` | door closed and locked, counting |
| `DONE` | final: `items` is what was taken (empty = nothing) |
| `NOT_OPENED` | never opened before `open_by_ms`: nothing taken, the hold is released |
| `FAILED` | no result possible: the terminal keeps the hold and asks again for 24 h, then releases it |

- `items[].sku` = the SKU the store sets in GoldSky Cael on each product (`attributes.sku`); or send our `product_id`.
- `sure: false` (or `needs_review: true`) for anything the recognition isn't certain of. **Report only what
  you are sure of as sure**: unsure lines are not charged.
- Keep a session's result for at least 24 h: after a power cut the terminal asks for it again by id.
- `media`: links to the video / photos for GoldSky's review page (kept 30 days on our side).

## What the terminal does

| Cabinet says | Terminal |
|---|---|
| `DONE`, sure lines | completes the hold at their total (at most $15); receipt on screen |
| `DONE`, some unsure / unknown SKU | charges the sure part only; the rest to the review queue (`GRAB_REVIEW` alert) |
| `DONE`, nothing taken | releases the hold, "nothing taken, not charged" |
| `NOT_OPENED` | releases the hold |
| no `DONE` within 60 s of closing, or silent 90 s | "receipt coming"; hold kept, asked again every minute, released after 24 h |
| door open over 60 s / 3 min | voice "please close the door" / `GRAB_DOOR_OPEN` alert |
| status silent 10 min | sales paused, `GRAB_CABINET_OFFLINE` alert |
