# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

GS-SSP is a multi-vertical Android platform (unattended car wash, vending, parking, EV charging, and attended retail POS), currently mid-way through a **multi-module Gradle restructure** (root project name `SSP`, package root `com.goldsky.ssp` — the old single-module `com.goldsky.carwash` app is gone). It handles card/QR payment across multiple acquirers and hardware vendors, and syncs configuration/telemetry with a shared Supabase backend.

Target hardware constraints (do not violate these when writing code):
- Android 7.1 (API 25) is the real deployment floor (`minSdk 25` on every module) — avoid APIs unavailable below API 25.
- Multiple vendor terminal hardware is in play (PAX IM30, WizarPOS Q3mini, ID TECH NEO2/NEO3), each behind its own `IHardwareProvider`/`IPaymentProvider` implementation — see Architecture below. Don't assume PAX-only or a fixed screen size across the whole codebase anymore; that constraint is per-app-shell, not global.

## Module layout

```
core/common    -- CoreConfig/HardwareConfig (isMock flags), QrUtils, TtsManager, FeedbackManager. No Android deps beyond core-ktx.
core/hardware  -- IHardwareProvider/IPaymentProvider/IScannerProvider/... interfaces + HardwareFactory/PaymentProviderFactory
                  (vendor-keyed registries -- see Architecture below). No concrete vendor code here.
core/data      -- Supabase client, DeviceRepository, TransactionRepository, ShadowManager, VipRepository, OfflineQueueManager,
                  DeviceAccessManager, KeyHealthMonitor, HeartbeatWorker, and friends. Package is still `com.goldsky.ssp.payment`
                  (unchanged from before the module split -- only the physical location moved).
core/payment   -- PaymentProviderFactory, WizarPOS P3 protocol (WizarPosP3Protocol/WizarPosSocketClient/WizarPosPaymentProvider).
core/ui        -- Shared Compose theme + legacy View-based kiosk UI (BaseAdActivity/AdActivity/VipActivity, FlipDigitView,
                  RotatingBrushView, WaterWaveView -- the last three are car-wash-specific visuals living in a module every
                  app shell depends on; don't assume a non-wash shell needs them).

feature/retail, feature/apex, feature/vending, feature/ev, feature/wash, feature/parking, feature/timer
               -- per-vertical screens/viewmodels. retail (checkout/dine-in/delivery/settings/staff-pin, Compose) and vending
                  are substantially built out; apex/wash/parking are single-file skeletons; ev is partial.

libs/pax, libs/wizarpos
               -- pure wrapper modules around vendor .aar/.jar files (PAX POSLink, ID TECH's SDK -- bundled inside
                  Universal_SDK_1.00.190_os.jar alongside cloudpos, not a separate artifact -- and WizarPOS's cloudpos SDK).
                  Zero Kotlin of their own. bundleDebugAar/bundleReleaseAar are deliberately disabled on both (AGP refuses to
                  re-package a local AAR inside another library's own AAR output; nothing needs that standalone artifact --
                  consumers use `implementation project(':libs:pax')`, which doesn't go through that task).

app/iris       -- holds the full counter checkout flow (cart/tip/payment/receipt/Insights, all three hardware vendors wired
                  -- see Architecture), i.e. the old monolith's `retail` flavor. Package/applicationId `com.goldsky.ssp.iris`.
                  **Confirmed 2026-08-27: this is correctly Iris's content** -- `feature:retail` belongs under Iris, full
                  stop, not something to duplicate elsewhere.
app/ourea      -- Desktop POS, first real build 2026-08-27 (see `docs/system_architecture.md` v2.33). Package
                  `com.goldsky.ssp.ourea`. Reuses `feature:retail`'s ViewModel/Repository/payment logic verbatim (same
                  hardware/payment/auth wiring as `app/iris`'s `MainActivity.kt`) behind a NEW UI (`OureaTheme.kt` +
                  `OureaScreens.kt`: dark sidebar-nav layout, product grid + cart panel, payment confirmation panel) styled
                  after 4 reference screenshots at `C:\goldsky\Requirment\Ourea` (visual reference from another product
                  called "Posly", not a written spec -- don't assume everything shown there is implemented; the rich
                  dashboard-analytics and in-app menu-category-management screens shown there were explicitly out of scope
                  and are NOT built). Only card-present payment is wired (the only one with real backing logic) -- the
                  reference's cash/QR/member-card payment buttons don't exist here, deliberately not built as non-functional
                  decoration. Verified: builds, installs, runs on emulator, no crash; full cart-to-real-payment flow not yet
                  exercised end-to-end (no synced catalog data on the test device yet).
                  Quick-service restaurant mode (2026-10-13): Settings > Business type = QUICK_SERVICE adds dine-in/take-out,
                  order note, daily call number (`OrderNumbers`), kitchen ticket (`ReceiptPrinterManager.printKitchenTicket`)
                  and `transactions.order_number/order_type/order_note`. Dish options are `products.attributes.modifier_groups`
                  (no CMP editor; format in `docs/migrations/2026-10-13_quick_service_orders.sql`).
                  Dine-in (Business type = DINE_IN, 2026-10-13): floor / checks / rounds / split payments in
                  schema `dine` (`dine.tables`, `dine.checks`, `dine.check_items`, `dine.payments`; NOT exposed through the API --
                  reads and writes only via the public `dine_*` RPCs, `docs/migrations/2026-10-13_dine_*.sql`); `DineRepository`
                  (core/data), `DineViewModel` +
                  shared screens in `feature/retail/.../dine/`. Tables are managed in Ourea Settings. The round being taken is
                  a SEPARATE RetailViewModel (`viewModel(key = "dine-round")`), never the counter cart. Kitchen tickets go to the
                  network printer in Settings (`NetworkKitchenPrinter`, ESC/POS 9100, GBK), falling back to the terminal's own.
                  QR ordering ("Ourea Scan", `web/ourea-scan`, Vite + React): customers order from the table QR
                  (`<site>/?t=<dine.tables.qr_token>`) through anon `scan_*` RPCs; orders wait in `dine.scan_orders` until staff
                  accept them on the floor (banner + chime), then they become the table's next round. Never show success the
                  server didn't confirm, never invent menu items.
                  Ourea Scan v2 (2026-11-08): GoldSky gold + sky colours (store leads, "Powered by GoldSky Ourea" signs), Beaver
                  states, sticky category tabs / search / allergy filter, order progress, call a server (`dine.service_calls`,
                  floor banner + "On my way"), dish photos and translated names from Cael (`attributes.image_url` / `name_i18n`).
                  Table ordering (2026-11-08, Chowbus-style): door screen, the table's order first, ONE shared cart per table
                  (`dine.scan_cart_items`, `scan_cart_rev` guard), per-store kitchen way (`dine.settings.scan_kitchen_mode`, 2026-12-01: FIRST_ROUND default -- a server confirms a table's first QR order, later ones go straight while the table has an OPEN check; AUTO / CONFIRM; `docs/migrations/2026-12-01_scan_first_round_confirm.sql`; the floor re-chimes every 30 s for an order waiting over 2 min).
                  One-sentence ordering (2026-11-08): `scan-assistant` action `order` -> lines on Beaver's AI card (`src/ai.jsx`,
                  the look for everything AI says), cart only on the customer's "Add all"; never a dish that isn't on the menu.
                  Table picks / enough-not-too-much (2026-11-08): party size + spice at the door, `plan` start (first round) and
                  `plan` enough (enough / more / less, one PORTION_RULE); allergies, no-spice and top-up size enforced server-side.
                  What customers ask, for the owner (2026-11-08): `dine.scan_chats.kind/product_ids/missing`, Apex tool
                  `guest_questions` (`apex_tool_guest_asks`), alerts `guest_missing` / `guest_diet` (Ourea/Iris + Cael).
                  Languages (2026-11-08): zh / en / fr / ar in `src/i18n.js`, Arabic right to left -- use Tailwind start/end
                  (ms/me/ps/pe/start/end), never ml/mr/left/right; dish explanations `explain` cached in `dine.dish_notes`.
                  One Beaver (2026-11-08): ordering and asking are one window (`VoiceOrder.jsx`, big mic + one card, owner's
                  choice -- no chat bubbles); `chat` sorts order / ask / both, then the order and question prompts run.
                  Kitchen display (2026-12-05): every kitchen ticket (`ReceiptPrinterManager.printKitchenTicket`, all paths) also goes
                  to `kitchen.tickets` (`KitchenRepository`, `kitchen_*` RPCs, `docs/migrations/2026-12-05_kitchen_display.sql`); an
                  Ourea set to Settings > Kitchen display opens on `KitchenDisplayScreen` (no PIN, bump / recall, manager PIN to leave).
                  "Print kitchen tickets too" off = screen only, but it still prints when no screen polled in 2 min or the send failed.
                  Bump -> counter Ourea's `KitchenReadyBar` ("Ready: T4", polls `kitchen_ready` every 5 s) and, for an online ticket
                  (`kitchen.tickets.order_id`), the order goes READY from the kitchen display (`ArkeOrderRepository.readyById`).
                  Kitchen display look (2026-12-05, owner): sticky notes on a cork board (replaced the glass-ui v2 Night look the same
                  day): paper = ticket kind, pin + a pen ring of time left to 10 min green / amber / red, LATE stamp, strike a line by tapping it, "DONE · 6"; "All day" list (stays up on screens >= 1000 dp) under three numbers: to make / late / average wait (2026-12-06, after the 胖达 reference). Stations (2026-12-06): Settings > Kitchen display > Station = the menu categories
                  (`products.attributes.category`) a screen shows (none = all, the pass); each clears its own lines (`kitchen.tickets.lines_done`,
                  `kitchen_lines_done`), the ticket is done -- online order READY -- when every line is; lines carry `product_id`, a line without
                  a category shows on every station (`docs/migrations/2026-12-06_kitchen_stations.sql`). Hold a line = sold out (stock COUNT 0).
                  No printer -> PDF (2026-12-05): `PdfPrinter` (core/data) draws what would print (receipts, kitchen tickets, bills,
                  reports; double size / height / bold kept) on an 80 mm page in the app's `files/prints`; on when no network printer
                  is set (Ourea defaults it on) and as the fallback when the network printer doesn't answer ("PRINTER OFFLINE" on top).
                  Settings > Receipt printer: switch, test page, Saved PDFs (preview + share via `PdfFileProvider`).
                  Sticky notes (2026-12-05, owner): online orders, sales history (one pile a day) and QR orders waiting are paper
                  notes (`feature/retail/sticky/StickyNote.kt`: paper colour = kind, pin = stage, stamps / tape / folded corner;
                  new ones slapped on a little crooked, like a hand). Online notes carry a time-left ring (to accept / to ready_by) and "Regular · order N" (`online_store_orders.customer_orders`, Arke phone count, `docs/migrations/2026-12-06_online_customer_orders.sql`). Iris keeps its lists; the KDS too (cork board).
                  Store close-out by tender (2026-12-06): the day report (Ourea / Iris) opens with every terminal's sales by
                  payment method + table QR pay + Arke + Uber Eats, grouped by where the money lands (drawer / card deposit /
                  Nuvei / Uber / prepaid), and every drawer's count (`retail_day_close`, `DayClose`, `docs/migrations/2026-12-06_day_close_by_tender.sql`).
                  Barcode scanners (2026-12-05): USB / BT keyboard-mode scanners via `ScanWedge` in Ourea's `dispatchKeyEvent`
                  (`OureaScanner.sink`: checkout adds, Products opens stock).
                  Pay at the table (2026-10-28): the same page's Bill shows the check and takes the card on Nuvei Simply
                  Connect (`supabase/functions/scan-pay`, `scan-pay-dmn`, `dine.online_payments`); the store's Nuvei account is
                  its `merchant_acquirer_accounts` row (ACTIVE, env int = sandbox). PAID only on Nuvei's server-side word.
app/aegis-wash, app/aegis-vend, app/aegis-ev
               -- the Aegis series (see taxonomy below): `com.goldsky.ssp.aegis.wash` (car wash, feature:wash),
                  `com.goldsky.ssp.aegis.vend` (self-service vending, feature:vending), `com.goldsky.ssp.aegis.ev`
                  (EV charging, feature:ev). Renamed 2026-08-27 from the old, wrongly-named `app/aegis`/`app/ourea`/
                  `app/sentinel` respectively -- content unchanged, only package/applicationId/module dir/label changed.
               -- `app/aegis-parking` does not exist yet; `feature/parking` is still a 1-file stub.
app/aegis-vend-screen -- Aegis Vend Screen (`com.goldsky.ssp.aegis.vend.screen`), added 2026-11-02: the big screen beside a
                  vending machine -- an ordinary Android display, always the SECONDARY of an Aegis Vend terminal whose technician
                  panel role is "主机（带大屏）" (default "单机" sends nothing). Paired with a 6-digit code it shows; follows the
                  terminal over Supabase Realtime Broadcast (`VendScreenLink`, core/data; no DB writes -- the terminal is often
                  on 4G, the screen on site Wi-Fi), shows `BigScreenContent` (feature:vending) and Cael ads when idle. Has its
                  own device identity (`VSCR_<android id>`) so Cael lists it and gives it a playlist. Vendor .so excluded.
                  The Q3 UPT has no video output (WizarPOS, 2026-11-02): a USB-C-to-HDMI cable can't drive a screen.
                  Aegis Vend showcase sale mode (technician panel, 2026-11-03, for showing prospects): a 6-item grid on the
                  terminal (`ShowcaseViewModel` / `ShowcaseScreen`, store's VEND products by `attributes.slot` else samples), PAY, real card
                  sale voided at once -- never a fake approval; MDB sales refused meanwhile. Real sites stay on MDB.
                  Coffee machines (2026-12-14, owner): technician panel > Machine type = coffee gives `CoffeeScreens.kt` (espresso look,
                  steaming / brewing / latte-heart cup, gold member card) and waits 3 min for VEND SUCCESS (a cup is brewed first), not 30 s.
app/aegis-flex -- Aegis Flex (`com.goldsky.ssp.aegis.flex`, feature:flex), added 2026-11-05: the card terminal in front of a
                  PARTNER's own machine -- the customer picks and pays on the terminal, the partner's controller hands the
                  product over (first lead: Outdoor Vend's firewood kiosk on an InHand EC3320). Copied from Aegis Vend without
                  MDB / big screen / VMC simulator; the sale screen is Vend's showcase grid. Only the controller's "dispensed"
                  keeps the money (`FlexController`): `Http` = our LAN API (`docs/partner/flex_controller_api.md`, status + dispense,
                  address per terminal in the technician panel; `tools/flex-controller-sim` stands in for the machine); none
                  set = `NotConnected`, every sale reversed at once under a TEST strip. Tiles can be drawn and animated
                  (`attributes.art`, e.g. "firewood"). The controller's status can list `sold_out` slots (grey SOLD OUT
                  tile, the rest still sell); idle = Wash's ad rotation (BaseAdActivity, 3 min). Vertical FLEX (2026-11-06,
                  `docs/migrations/2026-11-06_flex_vertical.sql`): sells the store's FLEX products (Cael "partner machine":
                  slot, quantity, art) and reports FLEX as devices.vertical_type with its version, so a terminal shared with
                  Wash is never read as an old Wash by guard_qr_payment_mode.
app/aegis-timer -- Aegis Timer (`com.goldsky.ssp.aegis.timer`, feature:timer), added 2026-09-23: the time-based product family
                  (pay -> terminal times the session and HOLDS an output ON, countdown on screen) -- first product is the
                  self-service vacuum beside the wash ($2/4min, $3/5min, card-only, alarm-only on fault). Deliberately NOT a
                  wash config mode: wash is a pulse-count vertical. So far only an on-site output test screen
                  (HoldTestScreen, `IGpioProvider.holdRelayOutput`/`releaseHold`); no payment/customer flow yet.
app/aegis-laundry -- Aegis Laundry (`com.goldsky.ssp.aegis.laundry`, feature:laundry), added 2026-10-14: self-service laundromat,
                  its OWN app -- not a mode of Aegis Wash (a laundry change must never mean redeploying the car washes, and
                  `DispenseEngine` routes Q3mini + WASH to the built-in 2-relay board, which can't drive 8 machines). 0.x
                  prototype: only `LaundryPaymentScreen`, a static demo (hard-coded machines, START CYCLE shows a toast), as a
                  plain launcher app -- deliberately not HOME and no boot start, so it never takes a test terminal over from
                  Wash/Timer. Planned (2026-10-14 assessment): one Q3mini for 8 machines through an RS485 Modbus 8-relay
                  module on the serial port (local, works offline), reusing Wash's payment / void-on-failure / records.
Aegis QR (2026-12-07, owner named it; DESIGN ONLY, no code yet) -- the phone-pay box with no card terminal, answer to
                  WeVend PayQR: GoldSky's own EdgeNexus gateway (`C:\workspace\gs-EdgeNexus`, ESP32-S3; firmware needs an Aegis QR mode, §25.8) in the machine + a fixed QR sticker; the customer pays on `web/ourea-scan ?q=<token>`
                  through Nuvei online checkout (no Interac), the box pulses the machine, no ack in 20 s = void. Technical ids stay
                  `qrbox` (schema `qrbox`, `qrbox-*` functions, `vertical_type = 'QRBOX'`). `docs/system_architecture.md` §25,
                  draft `docs/qr_box_design.md`. Phase 1 built + sandbox-tested 2026-12-07: `qrbox-pay` / `-pay-dmn` / `-link` /
                  `-sweep` (pg_cron 10 s), page `QrApp.jsx`, Cael "Aegis QR" page, box simulator `tools/qrbox-sim` (stands in for the
                  firmware; `state-test.sql` = 21 rolled-back checks). One box drives up to three machines (`qrbox.machines`, one sticker per output, own name / photo / pulses /
                  packages; `2026-12-07_aegis_qr_machines.sql`). EdgeNexus firmware Aegis QR mode written 2026-12-07 (gs-EdgeNexus 5e36325, v1.1.0,
                  `firmware/components/qrbox`, set up over the serial console) -- builds, not yet run on a board. Nuvei's DMN never arrived in the
                  sandbox: the sweep asks Nuvei about payments left OPEN 6 min. Not the Aegis terminals' own phone-QR pay (`qr_payment_live`, still off).
Vending, three modes (2026-12-12, owner; DESIGN ONLY beyond Aegis Vend, `docs/vending/`): (1) card reader on someone's machine = Aegis Vend;
                  (2) our own machine (Aegis as the brain + slot driver board over serial) = a controller type INSIDE Aegis Flex, not its own app;
                  (3) AI open-door fridge (pre-auth -> door opens -> take -> settle on close) = new app **Aegis Grab** (`app/aegis-grab`,
                  `com.goldsky.ssp.aegis.grab`, schema `grab`, `vertical_type = 'GRAB'`), reusing Flex's pre-auth / pay-by-quantity code from a shared module.
                  Built 2026-12-12 (owner: "build what can be built"): mode 1 -- Vend sales carry product_id by slot + VEND_MACHINE_OFFLINE;
                  mode 2 -- `SlotBoardController` in feature/flex (our GS-SLOT v1 protocol, `docs/partner/gs_slot_board_protocol.md`,
                  serial `serial:9600` or TCP `board://`, alt slots `attributes.slots`, slot faults, tech-panel slot test, `tools/slot-board-sim`);
                  mode 3 -- `app/aegis-grab` + `feature/grab` (depends on feature:flex for FlexPayment / theme / PIN): fixed $15 hold, cabinet API
                  `docs/partner/grab_controller_api.md`, sure lines only, session journal + recovery by id, schema `grab`
                  (`docs/migrations/2026-12-12_aegis_grab.sql`, applied), Cael IoT > Aegis Grab review page + GRAB products (`attributes.sku`),
                  `tools/grab-sim`. Not on real hardware yet; Grab is card only (VIP later).
app/demo-vmc -- GoldSky Demo Vending (`com.goldsky.ssp.demovmc`, 2026-12-12, owner: a lifelike modern vending machine on an Android
                  tablet, for demos and for testing mode 1): the tablet IS the machine's controller (VMC) -- shelves of drawn products
                  (fictional brands), pay -> VEND REQUEST to a YL-MDB232 box (USB-RS232, usb-serial-for-android via jitpack) -> the Aegis
                  Vend terminal on the box's MDB port takes the card -> drop animation -> VEND SUCCESS. Standalone: no Supabase, no Aegis
                  code, no payment code, nothing approves a sale but the reader. "Test price" ($0.10 per sale, shown on screen) on by
                  default; staff panel = 5 taps on the logo (Chinese). Box over TCP for an emulator: `tools/mdb232-vmc/mdb232_box_sim.py`.
Vendor SDK stub types not backed by any real AAR (`com.pax.dal.*`, `com.pax.neptunelite.api.*` -- the NeptuneLite DAL API,
distinct from the POSLink AAR in libs/pax) live in `core/hardware/src/main/java/com/pax/**`, shared by every app shell.

### GoldSky brand taxonomy (authoritative, confirmed 2026-08-27 -- see `docs/system_architecture.md` v2.29)

| Code name | Meaning | Maps to |
|---|---|---|
| GoldSky Raqia | 天空结构 | GS-SSP itself (system foundation), not a specific app |
| GoldSky Cael | 天空空间 | CMP (`gs-ssp-cmp`, already correctly branded there) |
| GoldSky Ourea | 山神 | Desktop POS (attended counter checkout) -- `app/ourea`, first build 2026-08-27 (see above) |
| GoldSky Iris | 虹 | Handheld POS -- `app/iris`, confirmed to correctly hold `feature:retail`'s counter checkout flow |
| GoldSky Aegis | 盾 | Unattended-terminal **series brand** -- NOT a single app, see below |
| GoldSky Apex | 顶峰 | AI assistant |
| GoldSky Arke | 彩虹女神 Iris 的姐妹、信使 | Online ordering (owner 2026-11-16): pickup, the store's own delivery (2026-11-17: zones by postal code prefix, drivers on Ourea / Iris's delivery screen, nothing collected at the door), third-party delivery later. Customer page = `web/ourea-scan` `?s=<slug>` / `?o=<token>` (`ArkeApp.jsx`, sharing Scan's pieces); schema `online`; Edge Functions `arke-pay*`; orders handled on Ourea (`feature/retail/arke`); Cael Devices > Online Ordering. Design: `docs/online_ordering_design.md`. Store page = the regulars' one way in (2026-12-06): "Most popular" strip (`online_menu.popular`, 30-day best sellers across counter / tables / online, >= 3 dishes sold 3+ times or none) and "Eating here" (stores with QR tables: in-page scanner where BarcodeDetector exists, only the `?t=` token is taken) |

**Aegis is a series, not one app.** wash/vending/parking/EV are each a SEPARATE, independently-installable app, all branded under "Aegis" -- not one app with flavors/modes selecting the vertical. Naming convention: sub-package form, package `com.goldsky.ssp.aegis.<vertical>` (e.g. `com.goldsky.ssp.aegis.wash`), module dir `app/aegis-<vertical>` (e.g. `app/aegis-wash`), applicationId matches the package, display name "GoldSky Aegis Wash" style. `app/aegis-parking` is the one vertical not yet built.

Don't guess names from whatever directories happen to exist -- check this table first.
```

`BootReceiver` (auto-launch on `BOOT_COMPLETED` for unattended kiosk startup) has been recreated in `app/aegis` (wash); if you're building out the still-pending `aegis-vend`/`aegis-ev`/`aegis-parking` shells, check whether it needs to be added there too rather than assuming it carries over automatically.

## Build & Run

Gradle project (Groovy DSL, AGP 8.7.3, Kotlin 2.0.0, JVM target 11 everywhere).

```bash
./gradlew assembleDebug                 # build every module's debug output
./gradlew :app:iris:assembleDebug       # build just one shell, e.g. Iris (retail counter checkout)
./gradlew :app:iris:installDebug        # install to connected device/emulator
./gradlew clean
```

Unit tests exist per-module now (`core/data`, `core/payment`, `app/iris` each have `src/test`; JUnit 4, `testOptions.unitTests.returnDefaultValues = true`, no Robolectric/Mockito needed so far):

```bash
./gradlew testDebugUnitTest                        # every module's unit tests
./gradlew :core:payment:testDebugUnitTest           # one module
./gradlew test --tests "com.goldsky.ssp.iris.hardware.idtech.SaleResolutionGuardTest"
```

### Local configuration secrets

`local.properties` (gitignored) must contain `supabase.url` and `supabase.key`. All five current app shells (`app/iris`, `app/ourea`, `app/aegis-wash`, `app/aegis-vend`, `app/aegis-ev`) wire these into `BuildConfig.SUPABASE_URL`/`SUPABASE_KEY` via the same `Properties`-loaded-from-`rootProject.file('local.properties')` pattern. Each app builds without them but Supabase-backed features fail.

### Vendor SDK stubs vs. real AARs

Two different things live under `com.pax.*`/`com.idtechproducts.*`/`com.cloudpos.*` package names and it matters which:
- **Real vendor code**: `com.pax.poslink.*` (from `libs/pax`'s `PAX_POSLinkAndroid_20260202.aar`), `com.cloudpos.*` (from `libs/wizarpos`'s `cloudpos_sdk.aar`), `com.idtechproducts.device.*` (bundled inside `libs/wizarpos`'s `Universal_SDK_1.00.190_os.jar`, despite the module name).
- **Local stubs, no real backing AAR in this repo**: `com.pax.dal.*` (NeptuneLite DAL — `IDAL`/`IUart`/`IScanner`/`ISys`/`IPed`/`IPicc`/`IDeviceControl`) and `com.pax.neptunelite.api.NeptuneLiteUser`, hand-written under `core/hardware/src/main/java/com/pax/**` (shared by every app shell, not just iris). They exist purely so the project compiles without the proprietary NeptuneLite AAR (which nobody has dropped in here) — same rationale as the pre-refactor monolith's PAX stub pattern. Keep signatures compatible with the real SDK if you ever get the real AAR.

Hardware-dependent providers detect mock mode via `BuildConfig.IS_MOCK` / `HardwareConfig.isMock` (not `Class.forName` SDK-absence detection anymore — that pattern got replaced during the module split) and branch internally; preserve this for any new vendor integration.

## Architecture

Two vendor-keyed registries in `core/hardware`/`core/payment`, both throwing `IllegalArgumentException` if nothing's registered for the requested vendor (fail-closed, not a silent no-op):
- `HardwareFactory.registerHardwareProvider(vendor, IHardwareProvider)` / `getHardwareProvider/getScannerProvider/getPrinterProvider/getSerialProvider/getMdbProvider/getGpioProvider(vendor)`.
- `PaymentProviderFactory.registerPaymentProvider(vendor, IPaymentProvider)` / `getPaymentProvider(context, vendor)`.

Nobody registers these automatically — it's each app shell's `MainActivity.onCreate()` job to construct every vendor's hardware provider, call `.init(context)` on it, register it into `HardwareFactory`, then pull `.getPaymentProvider()` off it (a vendor-specific accessor, not part of `IHardwareProvider`) and register that into `PaymentProviderFactory`. **`init()` must run before `getPaymentProvider()`**: WizarPOS's payment provider captures its `POSTerminal` handle by value the first time `getPaymentProvider()` is called, and that handle is null until `init()` sets it — call order matters, it's not just a style preference. See `app/iris/MainActivity.kt` for the reference wiring across all three vendors (PAX/IDTECH/WIZARPOS).

`MockHardwareProvider` classes exist per vendor but nothing currently instantiates or registers them — mock behavior lives inside each real provider's own `BuildConfig.IS_MOCK` branch instead (see above), not via factory-level provider swapping. Don't wire `MockHardwareProvider` in without checking whether that's actually still the intended pattern.

### Payment
- The intended fault-tolerance contract (per `docs/system_architecture.md`, written for the old monolith but still the right principle): if bank authorization succeeds but the hardware relay/dispense fails to ACK, void the transaction — never leave a charged-but-unfulfilled state. Verify this is actually wired for each vendor's payment provider rather than assuming it carried over.

### Cloud sync & telemetry (`core/data`, package `com.goldsky.ssp.payment`)
- `SupabaseClientProvider` / `SupabaseConfig` — Supabase client setup.
- `DeviceRepository` — device identity and auth token retrieval. A terminal links its anonymous session to its SN through `sync_device_identity`, which since 2026-10-14 needs the per-device secret the first link was given (`docs/migrations/2026-10-14_device_identity_secret.sql`); a reinstall / data wipe loses it, and a sys admin resets the device's identity in Cael (Organizations → store → devices, key icon). Store, location and acquirer of a device change only through `cmp_assign_device` / `cmp_set_device_acquirer` — API clients can't write those columns.
- `TransactionRepository` — writes transaction audit records to Supabase.
- `ShadowManager` — device shadow (desired/reported state) sync, versioned.
- `HeartbeatWorker` — periodic WorkManager heartbeat/telemetry reporting.
- `RemoteCommandManager` — subscribes to Supabase Realtime for remote commands (reboot, lock, etc.).
- `DiagnosticManager` — captures/reports error and maintenance events for remote troubleshooting. Every CRITICAL / WARNING row in `app_error_logs` is emailed (2026-12-09: trigger -> `alert-notify`, 30 min dedupe; NETWORK_OFFLINE only for an outage of 30 min+, KIOSK_COVERED_AT_BOOT not when the kiosk is back in front, 2026-12-10); recipients set in Cael Devices > Fault email (`ops.alert_email`: GoldSky operations, default service@goldsky.ca, never test orgs + each merchant's own; `2026-12-09_alert_email_settings.sql`), and pg_cron `device-offline-sweep` adds DEVICE_OFFLINE for an Aegis terminal of a real store silent 30 min -- no heartbeat AND no sale (+ a "back online" mail) -- `docs/migrations/2026-12-09_alert_email.sql`, `2026-12-09_offline_sweep_last_sale.sql`.
- `DeviceAccessManager` — process-wide lock/unlock state machine (remote LOCK command + admin `devices.is_active`), persisted so a remote lock survives a process restart.
- `KeyHealthMonitor` — tracks PAX POSLink result codes for signs that DUKPT/PIN-pad key injection is unhealthy and gates further card-present transactions until reset.
- `OfflineQueueManager`, `VipRepository`, `AdManager`/`AdSyncWorker`, `AnalyticsManager`, `CouponRepository` — offline transaction queue, VIP/membership, ad playlist sync, analytics, coupons.

When adding a new cloud-synced feature, follow the existing pattern: a dedicated singleton in `core/data`, Ktor + `kotlinx.serialization` for the wire format, and graceful offline degradation (never crash or block the UI when Supabase is unreachable — log and continue with cached/default state). `ConfigManager`'s 3-tier degrade (cloud → `context.filesDir` cache → bundled `assets/default_config.json`) is still the model to follow for anything config-shaped.

### Database conventions
New tables follow `docs/database_design.md` (§3 conventions, §2 inventory, §5 dine-in): one schema per business domain (e.g. `dine`), schemas other than
`public` reached only through `public.<domain>_<verb>` RPCs. Each vertical keeps its own transaction table in its own schema
(owner, 2026-10-28; e.g. dine-in = `dine.payments`) -- no shared `sales.*`, and never copy a payment into another vertical's table.

### Data models
`AppConfig`, `Product`, `DeviceShadow` mirror the Supabase schema described in `docs/database_design.md` (multi-tenant: `organizations` → `locations` → `devices`, generic `products` table with a `vertical_type` discriminator and JSONB `attributes` for industry-specific params).

## UI / visual conventions (from `.cursorrules`)

`.cursorrules` still describes a `ConstraintLayout`-only, dark "kiosk" theme (`#121824` navy background, amber/emerald accents) with `BaseAdActivity`'s immersive full-screen flags on every Activity. **That's the unattended-kiosk convention (wash/vending/EV), not what `app/iris` actually uses** — `app/iris` is Compose + standard `MaterialTheme`, staff-operated (PIN-locked, not idle-ad-driven), and none of those color values appear anywhere in its UI. Follow `.cursorrules` for the `aegis-wash`/`aegis-vend`/`aegis-ev` unattended-kiosk shells; follow `app/iris`'s existing Compose/Material3 screens as the reference for retail-style, staff-operated UI instead.
