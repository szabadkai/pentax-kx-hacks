# Doom: first camera test

Card `KX` (= `xpan/cards/8-filmsim2-app-doom/`, written 2026-11-14 and checked by SHA-1):

- `FWDC206B.BIN`: film-sim v2 + launcher v3 + Doom loader, SHA-1 `263fed5c…6ee2`
- `APP/DOOM.BIN` (`bd2494f5…`), `APP/DOOM1.WAD` (shareware 1.9, `5b2e249b…`)
- also on the card, untouched: `DCIM/` (your photos), `APP/HELLO.TXT`

## 1. Update (the same kind as v2 → v3)

From the camera's v3 the updater rewrites only `0x10700000` (launcher) and `0x107F0000` (checksum word). In the
simulator a power cut in either still boots normally, and MENU + the stock card (`cards/2-stock-1.03`) restores stock.
Phase 1 rewrites the body-CPU flash as on every update (same bytes as now).

1. Power: AC adapter or fresh batteries with a green indicator.
2. Card in, **hold MENU, power on** → PROGRAM UPDATE → YES. Wait for it to finish, power off.

## 2. Doom

1. Power on normally. On the status screen **hold Av, press MENU**.
2. A "DOOM" text screen with a progress bar while the WAD loads (4 MB, a few seconds), then the title and the demo.
3. **OK** opens the menu; **OK** three more times = New Game, Knee-Deep in the Dead, Hurt Me Plenty.
4. Play: 4-way walk/turn, Av held = strafe, shutter = fire (half press = use), OK = use, e-dial = weapon,
   AF/AE-L = run, INFO = automap, PLAY = Doom menu. From DOOM.BIN v2: the frame rate shows top right (GREEN hides
   it), LV toggles low detail.
5. **Hold MENU 1 s** to quit. The status screen should come back as before.

## What to tell me

- Did the title and demo show, and in what colours (wrong colours = a video-layer issue, not Doom)?
- How smooth it feels (the sim guess for the camera is ~15–20 fps).
- Did quitting bring back the normal status screen? Did the camera shoot normally afterwards?

## If something goes wrong

- **Red screen for 3 s, then back to the camera:** the loader rejected `DOOM.BIN` (damaged file). Recopy it.
- **"DOOM1.WAD NOT FOUND" / "DOOM ERROR" screen:** any key returns to the camera. Note the text.
- **Freeze or a garbled screen:** take the battery out. Doom never writes flash, so the camera boots as before.
  This is the one real unknown: running code loaded into RAM (CPU instruction cache) has never been tried on the
  camera.

## Optional: speed measurement

Copy `cards/8-filmsim2-app-doom/extra/DOOMARGS.TXT` (`-timedemo demo3`) into the card's `APP` folder. Av + MENU then
plays demo3 as fast as possible (~2 min) and ends on a "DOOM ERROR" screen reading
`timed 2134 gametics in N realtics (X fps)`: that title is expected. Tell me the numbers; the simulator gives 27.7 fps.
Delete `DOOMARGS.TXT` afterwards to play normally.
