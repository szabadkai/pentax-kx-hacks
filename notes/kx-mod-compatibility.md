# Mod compatibility on firmware 1.03

Measured, not assumed. Every mod in `decomp/mods/` was rebuilt from this repository's
sources with the Softune toolchain and its `FWDC206B.BIN` compared byte for byte with the
stock image and with every other mod's image.

How the numbers below were produced: build the mod, take its `kx_dec.bin` (decrypted main
image + the stock body-CPU section), diff it against `fw/kx103_dec.bin`, then intersect the
changed-byte sets pairwise. The checksum fix-up word (`0x107FFFF0`) is excluded from the
overlap column because every build rewrites it.

## Shared rules

- The main image of every mod is assembled from the same unmodified stock image and relinked
  byte-identical (`decomp/README.md`); only the mod's own C, byte patches and the checksum
  word differ. Rebuilding stock alone reproduces the official `FWDC206B.BIN` exactly
  (SHA-1 `4a0bc0e1…541d`).
- All mods that link code put it in the shared free-flash window
  `0x1064FFD2–0x107FFFF0`, each at its own fixed base, so the allocations are disjoint by
  construction: filmsim/filmsim2 `0x10650000`, aflens `0x10660000`, autoiso `0x10670000`,
  xpan `0x10680000`, app `0x10700000`.
- Every `finish.py` guards its own allowed ranges, but none of them knows about the other
  mods. Combining mods works because the bases above do not collide — the guard is per
  build, not global. Any new mod must pick a base inside the window that nobody owns.
- One combined build must be produced by applying each mod's patches to stock **once**. Do
  not stack two already-built images; relink from source (that is what
  `decomp/mods/app/build.sh` does for its combinations) so the checksum is computed once.

## Measured footprint of each mod (bytes that differ from stock, checksum word excluded)

| Mod | Ranges | Bytes | Flash sectors |
|---|---|---|---|
| filmsim | `0x1054BA64–0x1054BA6E`, `0x10650000–0x10650040`, `0x10650100–0x10650A68` | 2 480 | 3 |
| filmsim2 | `0x103E5ACC–0x103E5AD4`, `0x104E16F4–0x104E16F8`, `0x1054BA64–0x1054BA6E`, `0x10650000–0x10650040`, `0x10650100–0x10650A68` | 2 504 | 5 |
| xpan | `0x102DB2FA–0x102DB302`, `0x103D24F2–0x103D24FA`, `0x103D6D22–0x103D6D26`, `0x103DD974–0x103DD978`, `0x103DDCB0–0x103DDCB8`, `0x10591450–0x10591474`, `0x10680000–0x10680BF4`, `0x10682000–0x1068209C` | 3 251 | 5 |
| aflens | `0x102F7D86–0x102F7D8A`, `0x104A11A8–0x104A11AC`, `0x104A459A–0x104A459E`, `0x10660000–0x10660DF8`, `0x10662000–0x106628C4` | 5 814 | 4 |
| autoiso (DSP) | `0x103610D4–0x103610D8`, `0x10361204–0x10361208`, `0x1036237C–0x10362380`, `0x1036250E–0x10362512`, `0x10362C70–0x10362C74`, `0x10362FC8–0x10362FCC`, `0x1036346E–0x10363472`, `0x10670000–0x106700B8` | 189 | 3 |
| app | `0x101E534E–0x101E5356`, `0x10700000–0x10702ED4`, `0x10704000–0x1070425C`, `0x10708000–0x10709958`, `0x1070C000–0x1070C570` | 20 111 | 3 |

Ranges are inclusive–exclusive and merged where the gap is 64 bytes or less; the raw diff
has more, smaller runs (e.g. app has 190 runs, all inside the five ranges above).

## Pairwise overlap (bytes changed by both mods, checksum word excluded)

filmsim and filmsim2 are the two versions of the same mod: filmsim2 changes **all 2 480
bytes that filmsim changes** (`0x1054BA64` and `0x10650000–0x10650A68`, only the WB-keep
constant differs in length) and adds its own two patches (`0x103E5ACC`, `0x104E16F4`).
They must not be combined — pick one.

Every other pair in the table above: **0 shared bytes**.

| | filmsim | filmsim2 | xpan | aflens | autoiso | app |
|---|---|---|---|---|---|---|
| filmsim | — | 2 480 (same mod) | 0 | 0 | 0 | 0 |
| filmsim2 | 2 480 (same mod) | — | 0 | 0 | 0 | 0 |
| xpan | 0 | 0 | — | 0 | 0 | 0 |
| aflens | 0 | 0 | 0 | — | 0 | 0 |
| autoiso | 0 | 0 | 0 | 0 | — | 0 |
| app | 0 | 0 | 0 | 0 | 0 | — |

Flash sectors touched, checksum sector `0x107F0000` aside:

| Mod | Sectors |
|---|---|
| filmsim | `0x10540000`, `0x10650000` |
| filmsim2 | `0x103E0000`, `0x104E0000`, `0x10540000`, `0x10650000` |
| xpan | `0x102D0000`, `0x103D0000`, `0x10590000`, `0x10680000` |
| aflens | `0x102F0000`, `0x104A0000`, `0x10660000` |
| autoiso | `0x10360000`, `0x10670000` |
| app | `0x101E0000`, `0x10700000` |

Only filmsim and filmsim2 share sectors, and only because they are alternatives.

## Built combinations (SHA-1 of `FWDC206B.BIN`, all rebuilt here)

| Combination | SHA-1 | Checked against |
|---|---|---|
| filmsim | `8eb89d4bdae41857174c772f1188748c9b93f00d` | `notes/kx-flash-recovery-plan.md` |
| filmsim2 | `aff3804393bf210fc79a3faec9fe905dbe2a5d23` | `notes/kx-filmsim-v2.md` |
| xpan | `a504dfe2941f9e7e2cc7e18499f4ca4356741e0f` | `decomp/mods/xpan/README.md` |
| aflens | `bf33ca23…` | `decomp/mods/aflens/README.md` |
| app (v3 sources) | `c4be1d5f856dd985bbc128e70aa937fffc4f96f1` | `notes/kx-app-launcher.md` |
| filmsim + xpan | `ebdd26c936e432ddc81535f2b46f9d794cc6919e` | `decomp/mods/xpan/README.md` |
| filmsim + aflens | `1fffffc924e8edcad46c7047ed13ce88cf1690ae` | `decomp/mods/aflens/README.md` |
| filmsim + aflens + xpan | `27687ead21e194d9e75565d359725ec504fd53e5` | `decomp/mods/xpan/README.md` |
| filmsim2 + app (v3) | `bb9aa22421207245dc3c0fd6155f39a7ed4b1ab5` | `notes/kx-app-launcher.md` |
| filmsim2 + app + doom | `263fed5c206426f1a9fba034cb7ec6afc9a36ee2` | `decomp/mods/doom/README.md` (the image on the camera) |
| filmsim2 + app + doom + xpan | `c32e3b2c1e7a6a3d867d9f48a8f9dcf9a38f811f` | `decomp/mods/xpan/README.md` |

The SHA-1 values match the documentation exactly for every combination whose hash is
recorded there. `filmsim + app` has no recorded hash because the app sources moved on to v3
after that build was made (see below).

## Caveats

- **autoiso is not a flash candidate on its own.** Its DSP half is compatible with
  everything above (0 shared bytes), but the body-CPU half lives outside this repository
  (`agents/autoiso/`), and the stock body-CPU section is carried verbatim: with a stock body
  `0x3466F = FF` would be used as a raw SVD. Both halves must be flashed together
  (`decomp/mods/autoiso/README.md`).
- **No combination scripts exist for autoiso** with the other mods; the byte-level result
  above says they would not collide, but that combination has not been built end to end.
- `filmsim + app` built from the current sources is `0dc5b4c182b2d86049a6cf9a35dc56495b0e64a8`,
  not the `33b793b5…` recorded in `notes/kx-app-launcher.md`: that hash belongs to app
  version 1, and the app sources in the repository are version 3. The difference is the
  app, not the film-sim half.
- doom, nes and tone are not firmware patches of the main image in the same sense: Doom is
  an SD-card binary (`C:\APP\DOOM.BIN`) that the app launcher loads, so it neither
  conflicts with nor occupies flash.
- The simulator boot of the four-mod image (`filmsim2 + app + doom + xpan`) passes
  `boot_initial_setting.scn` and `language_menu.scn`; `boot_hold_menu.scn` passes with a
  longer idle timeout (`-DstopIdle=60`), the same instruction count as stock (510 009 344).
