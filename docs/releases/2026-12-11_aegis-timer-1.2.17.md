# Aegis Timer 1.2.17 (2026-12-11)

## New
- Every button is in the bottom half of the screen (owner 2026-12-11: 253, now the vacuum
  terminal, doesn't answer touches in its top part). The top half only shows things.
  - Home, two units: unit names and rings up top; each unit's packages fill the bottom half.
    All packages show -- before, 253 showed only $2 of $2 / $3.
  - Home, one unit: name and picture up top, package cards in the bottom half.
  - Payment page: "Pay by Card", then "Scan Coupon / VIP" and "Cancel" side by side, all below
    the middle. VIP / coupon confirm page: Cancel / Confirm at the bottom.
  - Technician PIN: the pad covers the whole screen, keys in two rows of six in the bottom half.
  - Technician page: starts half a screen down, so any setting can be scrolled into the bottom
    half; "Switch / Payment tests / Back" are a bar at the bottom. System check and Payment test
    pages: the same, shown full screen.
- On a terminal with two of our apps, only the one set as the default Home app reports its type
  and version to the cloud, and the other no longer starts itself at boot (1bd8fab). Before, a
  Wash left on a vacuum terminal turned the terminal back to "WASH" in Cael.

## Tested
- Unit tests before the release build: feature/timer 11, core/ui 15, core/data 176, all passed.
- Q3 UPT emulator (480x480, 240 dpi), debug build: one-unit and two-unit Home, payment page
  (card + scan), PIN pad, technician page, System check, Payment test page -- every button from
  the screen's middle down. The VIP / coupon confirm page was not reached on the emulator (needs a
  real scan).
- Not yet on a real terminal.

## Install (253, vacuum, on 4G)
- Over USB, this APK only. Check the screen shows Home (no sale running) right before.
- After install, check the default Home app is Timer, and in Cael that 253 shows TIMER 1.2.17.
- Technician output settings are kept (25c per pulse, 500 ms, pulse adjust).

Commits: 1bd8fab, 5589b0e, version bump.
