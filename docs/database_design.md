# GS-SSP Database Design Specification v3.1

The shared Supabase (Postgres) database behind every GS-SSP app (Iris, Ourea,
Ourea Eye, the Aegis kiosks) and the CMP web portal.

**v3.0 (2026-10-13)**: rewritten against the live database. Adds the table
inventory by domain (§2), the naming / schema conventions every new table
follows (§3), the shared-orders direction for new verticals (§4), and the
dine-in schema (§5). The v2.6 "Nayax-Core" entities that were never built
(`distributors`, `alert_rules`, `alert_history`, `payout_batches`) are kept
as plans in §8, not as current tables.

**v3.1 (2026-10-14)**: device identity and device writes (§6.1): terminals prove
who they are with a per-device secret (`device_secrets`), `devices` is no longer
writable by API clients, and Cael assigns / moves devices through RPCs. Why a move
is refused while a device has transactions (§1). Dine-in (§5): Cael's floor is
read-only, rounds refuse sold-out dishes, terminals refresh the open check too.

---

## 1. Core model

```mermaid
erDiagram
    organizations ||--o{ locations : "has"
    organizations ||--o{ org_members : "CMP users"
    organizations ||--o{ staff : "terminal staff (PIN)"
    organizations ||--o{ products : "sells"
    locations ||--o{ devices : "houses"
    devices ||--o{ device_auth_map : "device logins -> store"
    devices ||--o| device_secrets : "identity secret (hash)"
    devices ||--o| device_shadows : "desired / reported"
    devices ||--o{ heartbeats : "reports"
    devices ||--o{ transactions : "takes"
    transactions ||--o{ transaction_items : "lines"
    organizations ||--o{ delivery_orders : "phone / WeChat orders"
    organizations ||--o{ vip_cards : "members"
    vip_cards ||--o{ vip_card_ledger : "balance moves"
```

- **organizations**: a merchant (store owner). Everything a store owns has `org_id`.
- **locations**: a site of the merchant; devices sit at a location.
- **devices**: a physical terminal, keyed by serial number `sn`; `vertical_type`
  (RETAIL / WASH / EV / VENDING / TIMER ...), `status`, `last_seen`, `remote_locked`.
- **device_auth_map**: the device's anonymous Supabase logins -> its `sn` and `org_id`
  (one row per login; a terminal signs in again after a reinstall or an expired session).
  Every device-side policy and RPC takes the store from here, never from a parameter.
  A row is only written by `sync_device_identity`, which needs the device's secret (§6.1).
- **device_secrets**: SHA-256 of each device's identity secret; no API role can read it.
- **products**: one generic catalog with `vertical_type`; industry details ride in
  `attributes` JSONB (category, tax_rate_bps, stock_qty, duration_sec, modifier_groups; wash: credit_cents -- what a promotion package runs for, e.g. $8 for 10 min = price 800, credit 1000; promo_label -- its frame label, e.g. "BUY 4 GET 1", default "SPECIAL"; vip_bundle -- may be kept on a new VIP code instead, through the vip_load_plans row of the same amount + bonus; VEND as sold by Aegis Flex: slot -- tile number, quantity -- units the partner controller hands over, default 1; art -- a drawn tile picture, "firewood").
- **transactions**: one payment attempt / sale (amount, subtotal / tax / tip cents,
  payment_status, method, card AID / BIN / brand, staff, refund approval,
  quick-service `order_number / order_type / order_note`, dine-in `check_id`).
  **A transaction has no `org_id` of its own**: reports and RLS find its store through
  `devices.org_id`. So moving a device to another store would carry its whole sales
  history with it -- `cmp_assign_device` refuses to move a device that has transactions
  (§6.1). Stamping `org_id` on each transaction is the real fix, planned for when each vertical's transactions move to its own table (§4); `dine.payments` already has it through its check.

---

## 2. Table inventory (live, 2026-10-13)

`public` unless noted. "→" marks the schema a table moves to under §3 (not yet moved).

| Domain | Tables | Written by |
|---|---|---|
| Tenancy & access | organizations, locations, org_members, invited_emails, profiles, permissions, capability_permissions, platform_settings | CMP |
| Devices & ops → `ops` | devices, device_auth_map, device_secrets, device_shadows, device_commands, heartbeats, app_error_logs, system_health_logs, maintenance_records, audit_logs, app_configurations | apps (self-reported device columns, heartbeat, logs), CMP (assignment, commands, config -- through RPCs, §6.1) |
| Staff | staff (PIN hash, role MANAGER / CASHIER / DRIVER) | CMP |
| Catalog | products (`stock_qty` / `low_stock_qty` columns since 2026-11-01, mirrored into `attributes.stock_qty`) | CMP |
| Sales & payment (each vertical's transactions move to its own schema, §4) | transactions, transaction_items, transaction_refunds, transaction_payment_answers (payment-app answers, SYS_ADMIN read only, filled by trigger from `transactions.acquirer_response`, `2026-11-08_payment_answers_void_sys_admin.sql`), qr_payment_sessions, acquirer_settlement_records, merchant_acquirer_accounts, hardware_acquirer_map | apps (sales), back office (settlement) |
| Retail inventory | **`retail`.stock_moves** -- every stock change (SALE / RETURN by triggers on PAID / refunded `transaction_items`, RECEIVE / COUNT / ADJUST by staff) | triggers; Iris / Ourea via `retail_stock_*`, Cael via `cmp_retail_stock_*` |
| Retail delivery → `retail` | delivery_orders (status = money OPEN / PAID / CANCELLED; delivery_stage = trip WAITING / OUT / DELIVERED, an OUT order is listed only on the driver's terminal), delivery_order_items | CMP / Apex (create), Iris (take out via `delivery_order_out` / `delivery_order_back`, collect = delivered) |
| Dine-in | **`dine`.tables, `dine`.checks, `dine`.check_items, `dine`.payments, `dine`.scan_orders, `dine`.scan_chats, `dine`.service_calls, `dine`.scan_cart_items, `dine`.settings, `dine`.dish_notes** (§5) | Ourea, Iris via `dine_*` RPCs; customers via `scan_*` RPCs |
| Members → `member` | **`member`.settings, `member`.members, `member`.points_ledger** (retail loyalty, 2026-11-01, `docs/migrations/2026-11-01_loyalty.sql`: member by phone per store; points earned on a PAID sale's subtotal through `member_record_sale`, a reward = an order discount; a whole refund undoes them by trigger, a partial refund takes back its pre-tax share of the earned points (`2026-11-01_loyalty_partial_refunds.sql`, REVERSE rows keyed `<sale>#r<n>`); `transactions.member_id`); vip_cards, vip_card_ledger, vip_load_plans, coupons, coupon_redemptions, coupon_attempts (still `public`; since 2026-11-08 created only through `cmp_create_coupons`, used through `coupon_check` / `coupon_redeem` / `coupon_release`, `2026-11-08_coupon_*.sql`; since 2026-11-12 the code is the store's running number `coupons.serial` + 4 random characters (`0123K7MQ`, shown `0123-K7MQ`), with `note` and `given_to/given_at/given_by_profile_id` (`cmp_give_coupons`), uses read through `cmp_coupon_uses`, `2026-11-12_coupon_serials.sql`) | Iris / Ourea via `member_*`, Cael via `cmp_member_*`; apps, CMP |
| Online ordering (Arke) | **`online`.stores, `online`.orders, `online`.payments, `online`.delivery_zones** (2026-11-16 / 2026-11-17, `docs/migrations/2026-11-16_arke_online_orders.sql`, `2026-11-17_arke_delivery.sql`): a store's link / hours / daily numbers (A pickup, D delivery) and its own delivery (zones by postal code prefix: fee, minimum; fee taxed at `delivery_tax_bps`); orders AWAITING_PAYMENT → NEW (paid) → ACCEPTED → READY → PICKED_UP, or → OUT_FOR_DELIVERY → DELIVERED (BACK = READY again, attempts kept) / REJECTED (refunded) / EXPIRED; `online.payments` is Arke's own transaction table (Nuvei; keeps the customer's email + language to mail the order link). Never copied into `delivery_orders`. **Uber Eats** (2026-11-17, `2026-11-17_uber_eats_orders.sql`): `online.orders.channel` ARKE / UBER_EATS (+ `external_id` unique per channel, `external_code`, `external_type`; status CANCELLED = the platform cancelled; Uber orders have no `online.payments` row), `online.uber_stores` (Uber store id → our store, sys admin), `online.uber_events` (webhooks by event_id + result), `online.uber_tokens` (cached API token) | customers via `online_*` (anon), `arke-pay*` edge functions via `online_pay_*` / `online_refund_*`, `ubereats-webhook` via `online_uber_*` (service_role), Ourea via `online_store_*`, Cael via `cmp_online_*` / `cmp_uber_*` |
| Ads → `media` | advertisements, playlists, ad_playback_logs | CMP (ads), apps (playback) |
| Store back office → `office` | **`office`.checklists, `office`.checklist_items, `office`.checklist_ticks, `office`.shifts, `office`.settings** (§5b); expenses, reminders, notes (still `public`) | Iris / Ourea / Apex via `office_*` RPCs; Cael via `cmp_office_*` (time clock) |
| AI assistant → `apex` | apex_messages, apex_knowledge | apex-assistant edge function |
| **Pending (待处理)** | `gp_*` (appointments, order_items, orders, products, profiles, settings, vehicles), `jc_*` (advertisement_logs, advertisements -- the member tables were dropped 2026-10-27, copies in `backup.jc_*_20261027`), `e_merchants`, `e_transactions` | not read or written by GS-SSP apps. Marked pending 2026-10-13 (`COMMENT ON TABLE ... 'PENDING: ...'`). Don't build on them; to be moved to `legacy` or dropped once their owners are known |

---

## 3. Conventions (every new table follows these)

### 3.1 One schema per business domain
`public` stops being the place for everything. A table lives in its domain's
schema and its name does not repeat the domain: `dine.checks`, not
`public.dine_checks`.

| Schema | For | Status |
|---|---|---|
| `public` | platform core for now, and the RPC functions the apps call | existing |
| `dine` | dine-in | **done 2026-10-13** |
| `office` | store back office (the Journal / 手账): checklists; expenses, reminders, notes to move | **checklists 2026-10-16** |
| `sales` | ~~shared orders / lines / payments~~ -- dropped 2026-10-28: each vertical keeps its own transactions (§4) | not built |
| `retail` | retail extension tables: stock_moves (2026-11-01, `docs/migrations/2026-11-01_inventory.sql`); drawer_sessions / drawer_moves (cash drawer, 2026-11-02, `docs/migrations/2026-11-02_cash_drawer.sql`) | **started 2026-11-01** |
| `wash`, `ev`, `parking`, `vending`, `timer` | each vertical's own extension tables | as each is built or migrated |
| `member` | loyalty (2026-11-01); VIP tables to move | **started 2026-11-01** |
| `kitchen` | kitchen display: tickets sent by the POS, bumped on the screen; screens last seen (`docs/migrations/2026-12-05_kitchen_display.sql`, `public.kitchen_*`) | **done 2026-12-05** |
| `testsim` | the shared test simulator (Cael Ops → Test simulator): controllers, requests; terminals and Cael only via `public.testsim_*` (`docs/migrations/2026-11-05_testsim.sql`) | **done 2026-11-05** |
| `media`, `apex`, `ops` | see §2 | to migrate |
| `legacy` | the pending `gp_*`, `jc_*`, `e_*` (§2) | pending |

### 3.2 Access
- A schema other than `public` is **not exposed through the API**. Apps reach it
  only through `public.<domain>_<verb>` functions: SECURITY DEFINER, store taken
  from `device_auth_map`, table privileges revoked from `anon` / `authenticated`.
- Every store-owned row carries `org_id` (and `location_id` where it matters); RLS
  as in §6 for the tables still read directly.

### 3.3 Names and columns
- Tables lower_snake_case plural (`checks`, `check_items`); foreign keys `<entity>_id`.
- Money integer cents `*_cents`; tax rates basis points `*_bps`; times `timestamptz` `*_at`; dates `*_day` / `*_on`.
- Status: `text` + `CHECK (status IN (...))`, upper-case values.
- Functions `<domain>_<verb>[_<object>]` (`dine_open_check`): every argument sent
  by the app (optional ones `DEFAULT NULL`, or PostgREST can't find the function),
  results JSONB `{success, message, ...}`.
- `COMMENT ON` every schema and table: what it is, which app writes it.

### 3.4 JSONB or a column
`attributes` / options JSONB for what is only displayed or configured (dish
options). Once something is filtered, summed, constrained or reported on, it
becomes a column. To promote: `products.attributes.tax_rate_bps`, `category` (`stock_qty` promoted 2026-11-01; the attributes key is a trigger-kept mirror for old readers).

### 3.5 Migrations
One file per change in `docs/migrations/YYYY-MM-DD_<what>.sql`, idempotent where
possible, applied in one transaction. Planned: Supabase CLI migrations
(`supabase/migrations`, `supabase db push`) so each environment records what it has applied.

---

## 4. Transactions: each vertical keeps its own (owner, 2026-10-28)

Each vertical records its sales and payments in **its own table, in its own schema** --
not one table shared by every vertical. This replaces the earlier direction (2026-10-13)
of one shared `sales.orders` / `sales.order_lines` / `sales.payments` for all verticals.

| Vertical | Its transaction table | Written by |
|---|---|---|
| Dine-in | `dine.payments` (each payment on a check; Ourea Scan attempts in `dine.online_payments`) | Ourea / Iris (`dine_record_payment`), Ourea Scan (`dine_online_pay_settle`) |
| Counter sales, delivery (Ourea / Iris) | `public.transactions` + `transaction_items` | the terminals |

Offline card sales (Iris / Ourea, 2026-11-01, `docs/migrations/2026-11-01_offline_card.sql`, opt-in per terminal with a per-sale and a count limit): with no internet a card sale goes to PAYWizard as "Deferred" and may be approved without the bank; `transactions.offline_auth` + `offline_status` PENDING_UPLOAD -> UPLOADED, or DECLINED (and `payment_status` DECLINED: no money came). The terminal uploads (TransType "Deferred") when the network is back and before a batch close.

Partial refunds (Iris / Ourea, 2026-11-01, `docs/migrations/2026-11-01_partial_refunds.sql`): the sale stays PAID and adds up `transactions.refunded_cents` / `refunded_tax_cents` (refunded_at + approver = the latest); one `transaction_refunds` row per refund (keyed by the terminal's refund_ref, so an offline retry never counts twice) and `transaction_items.refunded_qty`; written only through `transactions_partial_refund`. A whole-sale refund is not offered after a partial one. Reports: VOIDED / REFUNDED -> amount back; PAID -> refunded_cents back.
| Unattended (wash, timer, vend, laundry, EV) | `public.transactions` for now | the terminals |

- A new vertical (parking, EV sessions, appointments...) gets its own transaction table in
  its own schema (`parking.payments`, `ev.payments`...), next to the rest of its tables.
  The ones still in `public.transactions` move to their own schema one at a time, with a
  view keeping the old name readable during the move.
- Every transaction table carries the same core columns, so a store-wide report can add
  them up: `amount_cents` (food + tax) / `tax_cents` / `tip_cents`, `method`, a unique
  reference (`ecr_ref_num`), `device_sn` (the terminal it belongs to), `created_at`.
- A store-wide report (day close, HST, Apex, Cael) reads each vertical's table and adds them
  up. A payment is never copied into another vertical's table to make a report work: an
  Ourea Scan online payment is in `dine.payments` under the store's Ourea, never in
  `public.transactions`.
- Ourea's day close counts Ourea Scan online payments (owner, 2026-10-28): the day report
  adds `dine_online_sales(start, end)` (the calling terminal's ONLINE `dine.payments`, as day
  report rows: method `ONLINE`, staff "Ourea Scan") to its `transactions`; the store's day
  profit (`office_day_profit_for`, also 小海狸's `profit_today`) adds the day's ONLINE
  `dine.payments`. Only ONLINE rows, so nothing taken on a terminal is counted twice.
  Migration `docs/migrations/2026-10-28_day_close_online.sql`.
- Known overlap, to sort out when dine-in's reports are built: a card payment taken on the
  Ourea / Iris for a check is today in both `public.transactions` (the terminal's card flow,
  linked by `transactions.check_id`) and `dine.payments`. Reports must not count it twice.

---

## 5. Dine-in (`dine` schema)

| Table | Holds | Key rules |
|---|---|---|
| `dine.tables` | the floor: name, area, seats, sort | name unique per store among active tables; a table with a live check can't be removed |
| `dine.checks` | a seated table's check: check_no (daily per store), guests, server, OPEN → BILLED → PAID / VOID | one live check per table (partial unique index) |
| `dine.check_items` | lines sent to the kitchen, by `round`; options JSONB; VOID with `voided_by` | the round being taken stays on the device until sent |
| `dine.payments` | dine's transactions -- payments on a check: `amount_cents` (food + tax), `tax_cents`, `tip_cents`, method, `ecr_ref_num` unique, `device_sn` (the Ourea / Iris that took it; online: the store's Ourea) | the check closes when payments cover its total; split payments' tax adds up exactly to the check's |

| `dine.online_payments` | pay-at-table attempts from Ourea Scan (Nuvei): amount (food + tax), its tax part, tip, Nuvei session / transaction, OPEN → PAID / FAILED | only the scan-pay edge functions write it; PAID only once Nuvei confirmed it to the server, then it is also a `dine.payments` row (method `ONLINE`, `ecr_ref_num` `NUVEI-<TransactionID>`, `device_sn` the store's Ourea: app_version `*-ourea`, the one that opened the check, else the last seen); never a `public.transactions` row |
| `dine.scan_orders` | customer QR orders (Ourea Scan, `web/ourea-scan`): server-priced lines, note, PENDING → ACCEPTED / REJECTED, the check and round it became | never reaches the kitchen without staff; ≤ 3 pending and ≤ 8 per 10 min per table; a double tap (same `client_ref`) is one order |
| `dine.service_calls` | a customer calling a server from the table QR: reason WATER / BILL / HELP, OPEN → ACKED (staff, `acked_by`) / CANCELLED (customer) | one OPEN call per table (a second tap returns it); ≤ 6 per table per 30 min; an OPEN call older than 30 min is stale and shown nowhere |
| `dine.scan_cart_items` | the table's shared QR cart: who added each line (`guest_id` per phone, optional `guest_name`), dish, option ids, note, quantity | everyone at the table sees and changes it; sent as one order by `scan_submit_cart`; `dine.tables.scan_cart_rev` + 1 on every change (a send with an older rev is refused: `cart_changed`); ≤ 40 lines, ≤ 20 each; untouched 6 h = dropped |
| `dine.settings` | per-store dine-in settings: `scan_auto_kitchen` (QR orders approved at once; the first floor terminal accepts and prints them) | one row per org; no row = on (default on since 2026-11-08); set from Ourea (`dine_set_scan_auto_kitchen`) |

QR ordering: each `dine.tables` row has a secret `qr_token` (128-bit); the table's
QR is `<scan site>/?t=<qr_token>` (scan site set in Ourea Settings > Tables).
Customer RPCs, callable by `anon`: `scan_menu(token)`, `scan_submit_order(token,
items, note, client_ref)` (prices / options / tax from `products`, never from
the phone), `scan_orders(token, ids)` (status for the customer's page). Staff:
`dine_scan_pending`, `dine_accept_scan` (opens the check if needed, adds the order
as the next round, returns the kitchen ticket's content), `dine_reject_scan`
(reason shown to the customer), `dine_rotate_table_qr` (old printed codes stop working).
Calling a server (2026-11-08): customers `scan_call_waiter(token, reason)`, `scan_call_state(token)`
(the table's latest call of the last 30 min), `scan_cancel_call(token)`; staff `dine_service_calls`
(also in `dine_floor.service_calls`) and `dine_ack_call(id, staff_name)`. `scan_menu` also returns
`store.logo_url` and each dish's `image_url` (`attributes.image_url`, uploaded in Cael to
`ad-media/<org id>/dish-photos/`) and `names` (`attributes.name_i18n`, e.g. `{"zh": "…", "en": "…"}`).
Table ordering (2026-11-08): `scan_cart`, `scan_cart_add`, `scan_cart_set`, `scan_cart_clear`,
`scan_submit_cart(token, rev, note, client_ref, guest_name)` (prices through `scan_submit_order`; the order
keeps `guest_name`, each line `guest`), `scan_table_orders(token)` (the table's QR orders and its open
check's lines, for every phone at it); staff `dine_settings`, `dine_set_scan_auto_kitchen(on, staff_name)`.

Cael (CMP, signed-in users; read = org member, write = `dine.manage`): `cmp_dine_tables`,
`cmp_dine_save_table`, `cmp_dine_rotate_qr` (tables and table cards), `cmp_dine_floor` (live floor,
**read-only** in Cael since 2026-10-14). QR orders are accepted or turned down on the Ourea (or Iris)
in the store, which prints the kitchen ticket -- not in Cael: approving from a browser only flagged the
order for a terminal to pick up, which duplicated the terminal's own Accept and did nothing for a store
without one. `cmp_dine_approve_scan` / `cmp_dine_reject_scan` and the terminals' pick-up of
`scan_orders.approved_at` still exist but nothing in Cael calls them. A third-party POS integration
(push orders to another vendor's register / kitchen printing) is a separate design, for when a real
store needs it.

Two terminals on one floor (Iris as the waiter's handheld, Ourea at the counter) share everything
through these RPCs; each refreshes the floor **and the check it has open** every 4 s (an open check
that didn't refresh once let a terminal bill an old total). Races are settled in the database: a QR
order is accepted once (`dine_accept_scan` locks it), a table gets one live check (seating it twice
joins the same check).

AI menu guide (`supabase/functions/scan-assistant`, no login, the QR secret is the credential): answers in
the customer's own language from the dish facts in `products.attributes` -- `description`, `ingredients`,
`allergens` (Canada's priority allergens: peanut, tree_nut, milk, egg, wheat, soy, fish, crustacean, mollusc,
sesame, mustard, sulphite; `[]` = none, key absent = NOT RECORDED), `dietary` (vegetarian, vegan, halal,
gluten_free, no_pork, no_beef), `spice_level` 0-5, `guide` -- and never beyond them. Suggestions are checked
against the menu and only reach the cart when the customer taps Add. Every question and answer is kept in
`dine.scan_chats` (limits: per table per 10 min, per store per day; service role only, via
`scan_chat_allowed` / `scan_chat_record`). Migration `docs/migrations/2026-10-13_scan_assistant.sql`.
Since 2026-11-08 each row also has `kind` (ask / order / plan), `product_ids` (dishes Beaver suggested or heard)
and `missing` (asked for, not on the menu); the owner reads them through `apex_tool_guest_asks(org, from, to)` (小海狸
tool `guest_questions`) and two `apex_alerts` kinds, `guest_missing` and `guest_diet`
(`docs/migrations/2026-11-08_scan_guest_asks.sql`).
`dine.dish_notes` (2026-11-08): Beaver's explanation of a dish per language (product_id + lang, `facts_hash` of the
dish facts it was written from), service role only via `scan_dish_note_get` / `scan_dish_note_put`
(`docs/migrations/2026-11-08_scan_dish_notes.sql`).

Pay at the table (2026-10-28, `supabase/functions/scan-pay` + `scan-pay-dmn`, no login, the QR secret is the
credential): `scan_bill(token)` (anon) shows the table's live check, the balance and whether the store takes online
payment (an ACTIVE `nuvei` row in `merchant_acquirer_accounts`, whose `env` int / prod picks Nuvei's sandbox or live).
The customer pays all of it, an even share or an amount, plus a tip (`Tipping.kt`: 10 / 12 / 15 % of the amount
before tax, or custom up to max(that, $20)), on Nuvei's own card form (Simply Connect); the server sets the tax
part (as `DineRepository.taxOfPayment`) and refuses more than the balance minus what other phones at the table are
paying (15 min). Service-role RPCs: `dine_online_pay_open` / `_attach` / `_get` / `_settle` / `_fail`. A charge Nuvei
confirmed is always recorded, even on a check staff closed meanwhile (staff refund the overpayment); a wrong
amount stays OPEN with a reason for a person to look at. Refund (2026-10-28, `supabase/functions/scan-pay-refund`, signed-in terminal of the same store only): the Ourea's records list shows its online payments; a manager's PIN, then the whole payment is voided at Nuvei (not yet settled) or refunded (settled), and `dine.payments` gets `refund_status` VOIDED / REFUNDED, `refunded_at`, `refund_approved_by_*` (Nuvei's id in `online_payments.refund_transaction_id`; `refund_started_at` stops a double refund). A refund doesn't reopen the check; the day report and day profit leave it out. Staff see it on the floor (2026-10-28): `dine_floor` returns each check's `paid_cents` (cards show "Due $x of $y" once part is paid) and `online_paid`, the store's online payments of the last 30 minutes; the Ourea / Iris floor chimes once for each new one with a banner "T2 paid online $13.51 · $13.50 still owed / table settled" until tapped. A refunded payment is not paid: every paid-so-far sum skips rows with `refund_status` (`2026-10-28_dine_refunds_not_paid.sql`), so a share refunded on an open check is owed again; a PAID check stays closed. A store's Nuvei account is set in Cael (Organizations → store → Acquirers → Nuvei "Pay at table", sys admins): `supabase/functions/nuvei-online-setup` opens a test order with Nuvei (nothing charged) and only then saves the ids and secret and sets the row ACTIVE; "Turn off" sets it back to APPROVED. One account per org (every org has one location, 2026-10-28). The secret is write-only: `merchant_acquirer_accounts_safe` shows only `has_secret`, and since 2026-10-28 filters rows like the table's RLS (sys admin / own org; no anon -- it had listed every store's accounts to anyone). Migrations `docs/migrations/2026-10-28_scan_pay.sql`, `_dine_payments_device.sql`, `_day_close_online.sql`, `_scan_pay_refund.sql`, `_cmp_nuvei_online.sql`, `_dine_floor_online_paid.sql`, `_dine_refunds_not_paid.sql`.

RPCs (all `public`): reads `dine_list_tables`, `dine_floor` (also returns pending QR orders), `dine_get_check`;
writes `dine_save_table`, `dine_open_check`, `dine_send_items` (refuses a dish whose
`stock_qty` is 0: `sold_out`, as `scan_submit_order` does), `dine_void_item`,
`dine_update_check`, `dine_record_payment`; helpers `dine_device_org`,
`dine_check_total` (tax once per rate, half up, as `SalesTax.kt`).
`transactions.check_id` links each payment's transaction to its check.
Migrations: `docs/migrations/2026-10-13_dine_in.sql`, `_dine_in_payment_tax.sql`, `_dine_schema.sql`, `_dine_scan_orders.sql`,
`_cmp_dine.sql`, `_cmp_dine_console.sql`, `2026-10-14_dine_send_sold_out.sql`, `2026-11-08_scan_calls_brand.sql`, `2026-11-08_scan_table_cart.sql`.
End-to-end test kit (test store, server checks, fake kitchen printer): `tools/scan-e2e/`.

## 5b. Store back office (`office` schema)

The Journal (手账) on Iris / Ourea: notes, to-dos, expenses and checklists.
Checklists are the first tables in the schema; expenses, reminders and notes stay in
`public` (read directly by the apps under RLS) until they are moved.
`public.reminders` (to-dos) can be for one staff member (`assignee_id` / `assignee_name`, NULL = the whole
store) -- a handover note is one due now, shown to that person at sign-in on Iris; `done_by_name` records who
finished it (`docs/migrations/2026-10-16_reminders_assignee.sql`).

| Table | Holds | Key rules |
|---|---|---|
| `office.checklists` | a store routine (opening, closing...): name, `due_time` (store-local), `days` (bit 0 = Monday ... bit 6 = Sunday, 127 = daily) | name unique per store among active ones; removing one deactivates it |
| `office.checklist_items` | its steps, in order | a step taken out is deactivated, not deleted, so past ticks keep their text |
| `office.checklist_ticks` | a step done on a business day (America/Toronto): staff, terminal, time | one tick per step per day (unique index): two terminals ticking at once is one tick |

RPCs (all `public`, store from the calling device): reads `office_checklists` (the editor),
`office_today` (today's checklists by weekday, each step with today's tick); writes
`office_save_checklist` (create / edit / remove, steps sent in order with their ids),
`office_tick` (tick or untick a step for today). Editing is managers-only in the app;
any signed-in staff member ticks. Migration `docs/migrations/2026-10-16_office_checklists.sql`.

Time clock and tips (2026-11-01, `docs/migrations/2026-11-01_time_clock_tips.sql`): `office.shifts` -- one row per shift
(clock in / out, NULL out = on the clock; one open shift per person), punched on Iris / Ourea with the terminal's own time
and ref (`office_clock_in` / `office_clock_out`, idempotent on the ref, so an offline punch lands once at its time; up to 7
days back); a manager fixes or adds a shift with a required reason (`office_fix_shift`, Cael `cmp_office_fix_shift`).
`office.settings.tip_split` OWN / POOL_HOURS / POOL_EQUAL: a business day's tips (PAID transactions' tip_cents on the
store's terminals + Ourea Scan online tips) kept by whoever took them, or pooled and shared by minutes worked / equally,
largest remainder so shares add up to the cent (`office_tips(day)`, Cael `cmp_office_timesheet(org, from, to)`). A report
for payroll; nothing moves money.

Day profit (functions only, no tables): `office_day_profit(p_day)` -- the whole store's rough profit for a
business day: sales kept (PAID) before tax and tips minus that day's `expenses`, by category. The Day report
(Iris / Ourea) shows it; `apex_store_stats.profit_today` is the same figure for 小海狸 (both through
`office_day_profit_for(org, day)`, not callable from the API). Migration `docs/migrations/2026-10-16_office_day_profit.sql`.

小海狸's read tools (functions only, 2026-11-02, `docs/migrations/2026-11-02_apex_tools.sql`): `apex_tool_sales / products /
find_transactions / transaction / stock / members / staff / money / deliveries / journal(p_org, ...)`. EXECUTE for
`service_role` only -- the apex-assistant Edge Function calls them for the caller's store (never a store the model
names); amounts in cents, sales = PAID less partial refunds, local days, ranges capped at 400 days.

---

## 6. Row Level Security & multi-tenancy

Business data is isolated per **organization**.
- **CMP users**: `org_id IN member_org_ids()`; `has_permission('<key>')` for writes
  (`permissions` / `capability_permissions`).
- **Devices**: `org_id = (SELECT org_id FROM device_auth_map WHERE auth_user_id = auth.uid())`;
  device writes that need checks go through SECURITY DEFINER RPCs
  (`create_delivery_order`, `mark_delivery_order_paid`, `delivery_order_out` / `_back`, `dine_*`, `office_*`).
- **System admin**: `is_sys_admin()` bypasses the org filter for maintenance.
- Known gap: anonymous device sessions may read every org's active `products`
  (pre-launch policy); apps filter by their own `org_id`.

### 6.1 Devices: identity, assignment, what a terminal may write (2026-10-13 / 14)

**Identity.** A terminal signs in anonymously and links that login to its serial number
with `sync_device_identity(p_sn, p_secret_key)`. The first link of a device is handed a
random secret (trust on first use) that the app keeps (`DeviceRepository`, every shell);
later links must present it, or get `invalid_secret` and the refusal is counted on the
device (`devices.identity_rejected_at / identity_rejections`). Until 2026-10-14 the serial
number alone was enough, so anyone who knew one could act as that terminal. The session
that claimed the secret may link again without it (a terminal syncs from several places
at start-up). A reinstall or data wipe loses the secret: a sys admin resets the identity
in Cael (`cmp_reset_device_identity`: forgets the secret, unlinks every session of the
device, audit-logged), and the next terminal to link claims it.
Remaining gap: anyone can register a serial number not yet in `devices` and claim it
first; closing it means devices pre-registered by an admin.

**What API clients may write.** `devices` was updatable by anyone holding the public key
(policies `USING (true)`, columns `org_id`, `acquirer_account_id`, `is_active`,
`payment_test_enabled` granted). Now:

| Who | May |
|---|---|
| `anon` | nothing |
| a terminal (authenticated, its `sn` in `device_auth_map`) | read its own row; update `app_version, status, last_seen, service_units, remote_locked, remote_lock_changed_at` (and `sn` for the upsert, kept its own by `WITH CHECK`); insert a new device with no store |
| Cael member | read its stores' devices |
| sys admin (Cael), through RPCs | `cmp_assign_device(sn, org, loc)`, `cmp_set_device_acquirer(sn, account)`, `cmp_reset_device_identity(sn)`; alias through `update_device_alias` |

**Assigning / moving a device** (`cmp_assign_device`): the location must belong to the
store; a move to another store is refused while the device has transactions (§1); a move
re-points `device_auth_map` at once (store-scoped reads switch immediately), clears the old
store's acquirer link, queues `SYNC_CONFIG`, and writes `audit_logs` (`device.move` /
`device.assign`). Ourea and Iris check their identity every minute and, when the store
changed, drop the cached staff list and ask staff to reload (new catalog, carts cleared,
back to PIN sign-in) -- never an automatic restart, a payment may be under way.

Migrations: `docs/migrations/2026-10-13_cmp_assign_device.sql`,
`2026-10-13_devices_rls_lockdown.sql`, `2026-10-14_device_identity_secret.sql`.

---

## 7. Digital twin & shadowing
Used for non-blocking remote configuration.
1. **Desired state**: cloud writes `device_shadows.desired`.
2. **Edge sync**: the terminal gets a realtime event, applies it, writes `reported`.
3. **Conflict resolution**: incremental versions, so a stale cloud command can't
   overwrite a newer local technician change.

---

## 8. Planned, not built (from v2.6)
- `distributors`: regional partners above organizations (`organizations.distributor_id`).
- `alert_rules` / `alert_history`: smart alerts (OFFLINE, HARDWARE_FAULT, LOW_SALES; NEW → ACKNOWLEDGED → RESOLVED).
- `payout_batches`: settlement batches per organization.
These belong in `ops` under §3 when built.
