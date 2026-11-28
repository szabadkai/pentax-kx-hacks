Run from ~/pentax-kx-hacks/agents/xpan with ./run.sh NAME MSTEPS -DloadState=$HOME/pentax-kx-hacks/sim/state/idle420_configured_card.kxs ... (build: ./mk.sh)
xpan_shoot1.scn + -DloadStateKeepRom=true -DpatchFile=patches/force_size_33.patch  -> 4096x2304 16:9 JPEG (centre crop)
xpan_shoot1.scn + patches/force_size_23.patch                                      -> 2848x2848 1:1 JPEG
xpan_shoot1.scn + patches/sim_xpan_id40.patch                                      -> 4288x1584 65:24 JPEG (needs KxDisplay RZ_MAX diff)
lv_press.scn  (700M)  LV button -> live image on lcd (needs KxSensor + KxImageProc diffs); lv180 crc DD826040
lv_grid.scn   (1000M) Menu > Rec3 > Live View > Show Grid on, then LV: grid over live image (crc C169A732)
Patches are SIMULATION ONLY (in-memory -DpatchFile), never for flashing.
xpan_play.scn + sim_xpan_id40.patch (1000M)  -> shot + PLAY, expect-decoded 4288x1584 (screennail first shows squashed 3:2)
p169_play.scn + force_size_33.patch (1000M)  -> same for 16:9, expect-decoded 4096x2304
Diffs are against ~/pentax-kx-hacks/sim/base/r10. Regression: suite/capture-suite.sh (r10 suite, run sequentially) -> CAPTURE SUITE PASS with build/kx.
