; autoiso DSP hooks, hand-assembled FR (Fujitsu FR, big-endian) at 0x10670000 (free flash, all FF in stock 1.03).
; gen.py turns this listing into patches.txt; every hex word here is checked against objdump -m fr30 by build.sh.
; Calling convention: args r4-r7, result r4, r8-r11/r14/r15 callee-saved, r12/r13/r0-r3 scratch.
; Constants: CamSettings ca3d6 = mode index (5 = M), cebe8 = "fixed-ISO-only screen class" (modes 1,5,6,7),
;            8974 = commit general ISO idx (0x35, 1F 04), 8d62 = Set(0x45, isoTable[idx]) (idx 0 -> FF = AUTO).
;
; aiso_cls(cam r4, mode r5) @10670000  -- replaces cebe8 in Scr0104 sub_103624F4: M -> class 0 (P-style AUTO/fixed rows)
10670000 A855          cmp   #5,r5
10670002 F205          beq:d 0x1067000E
10670004 C004          ldi:8 #0,r4
10670006 9F8C103CEBE8  ldi:32 #0x103CEBE8,r12
1067000C 970C          jmp   @r12
1067000E 9720          ret
; aiso_set(cam r4, idx r5, b2 r6, ac r7) @10670010  -- replaces 8974 at the 3 in-screen selection sites:
;   stock 8974, then in M also 8d62(cam, idx): 0x45 follows the selection (AUTO -> FF)
10670010 1781          st    rp,@-r15
10670012 8FE0          stm1  (r8,r9,r10)
10670014 8B48          mov   r4,r8
10670016 8B59          mov   r5,r9
10670018 8B6A          mov   r6,r10
1067001A 9F8C103C8974  ldi:32 #0x103C8974,r12
10670020 971C          call  @r12
10670022 8B84          mov   r8,r4
10670024 9F8C103CA3D6  ldi:32 #0x103CA3D6,r12
1067002A 971C          call  @r12
1067002C A854          cmp   #5,r4
1067002E E307          bne   0x1067003E
10670030 8B84          mov   r8,r4
10670032 8B95          mov   r9,r5
10670034 8BA6          mov   r10,r6
10670036 9F8C103C8D62  ldi:32 #0x103C8D62,r12
1067003C 971C          call  @r12
1067003E 8D07          ldm1  (r8,r9,r10)
10670040 0781          ld    @r15+,rp
10670042 9720          ret
; aiso_norm(this r4) @10670050  -- replaces 103637CA in Enter: in M the selected value B3 = M-ISO idx B4 (0 = AUTO)
10670050 1781          st    rp,@-r15
10670052 1708          st    r8,@-r15
10670054 8B48          mov   r4,r8
10670056 C50D          ldi:8 #0x50,r13
10670058 0084          ld    @(r13,r8),r4
1067005A 9F8C103CA3D6  ldi:32 #0x103CA3D6,r12
10670060 971C          call  @r12
10670062 A854          cmp   #5,r4
10670064 E304          bne   0x1067006E
10670066 CB4D          ldi:8 #0xB4,r13
10670068 0280          ldub  @(r13,r8),r0
1067006A CB3D          ldi:8 #0xB3,r13
1067006C 1280          stb   r0,@(r13,r8)
1067006E 8B84          mov   r8,r4
10670070 0708          ld    @r15+,r8
10670072 0781          ld    @r15+,rp
10670074 9F8C103637CA  ldi:32 #0x103637CA,r12
1067007A 970C          jmp   @r12
; aiso_cancel(this r4) @10670080  -- replaces 10363DFC (MENU / vslotA0): stock restore, then in M 8d62(cam, BD)
;   (BD = M-ISO idx saved at Enter; stock only restores 0x45 when B4 changed, but AUTO leaves B4 alone)
10670080 1781          st    rp,@-r15
10670082 1708          st    r8,@-r15
10670084 8B48          mov   r4,r8
10670086 9F8C10363DFC  ldi:32 #0x10363DFC,r12
1067008C 971C          call  @r12
1067008E C50D          ldi:8 #0x50,r13
10670090 0084          ld    @(r13,r8),r4
10670092 9F8C103CA3D6  ldi:32 #0x103CA3D6,r12
10670098 971C          call  @r12
1067009A A854          cmp   #5,r4
1067009C E30A          bne   0x106700B2
1067009E C50D          ldi:8 #0x50,r13
106700A0 0084          ld    @(r13,r8),r4
106700A2 CBDD          ldi:8 #0xBD,r13
106700A4 0285          ldub  @(r13,r8),r5
106700A6 CB2D          ldi:8 #0xB2,r13
106700A8 0286          ldub  @(r13,r8),r6
106700AA 9F8C103C8D62  ldi:32 #0x103C8D62,r12
106700B0 971C          call  @r12
106700B2 0708          ld    @r15+,r8
106700B4 0781          ld    @r15+,rp
106700B6 9720          ret
