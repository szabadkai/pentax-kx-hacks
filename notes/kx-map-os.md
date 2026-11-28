# K-x DSP: RTOS kernel, interrupts, tasks, C/C++ runtime (map2 `map-os`, 2026-11-06)

Names: [kx-names-os.tsv](kx-names-os.tsv) (366 entries: 111 C, 191 L, 64 G). Tags: [C] read end to end or seen running, [L] likely, [G] guess.
Tools used: objdump call graph over `decomp/analysis/functions.txt`, cov r1 (`agents/cov/coverage.tsv`), two local sim runs (`agents/map-os/run1`: idle420 state + RAM dump; `run2`: cold boot with a probe on `Mailbox::Send`). Scripts: `agents/map-os/{cg,dis,tasks,tasks2,tasks3,msgs}.py`.

## 1. Kernel: μITRON 4.0 style, 0x100F9000–0x100FE400

- **[C] μITRON 4.0 error codes and calling style:** E_ID −18 (0xEE), E_PAR −17, E_CTX −25, E_NOEXS −42, E_NOID −34, E_RSATR −11; `twai_flg(id, ptn, mode, &p, tmo)` order. Services are plain C functions entered through **`int 0x40` with the function address in r12** (99 call sites). The trap handler `0x100F98B2` saves the context, stores the frame pointer in `0x6A0142E8`, raises ILM to 0x1E, calls `@r12`, and runs two empty trace hooks (`0x10553BB4/BBE`).
- **[C] Config block `0x100FE460`** (ROM): control-block pointers and u16 max IDs at `0x100FE4A8`:

  | Object | CB table | rec | max | services (all named in the TSV) |
  |---|---|---|---|---|
  | alarm handler | `6A010838` | 0x18 | 40 | `acre_alm 100F9C38`, `sta_alm 100FB5A8`, `stp_alm 100FC350` |
  | cyclic handler | `6A010BF8` | 0x1C | 20 | `acre_cyc 100F9CB0`, `sta_cyc 100FB644`, `stp_cyc 100FC3C4`, `del_cyc 100FA628` |
  | variable mempool | `6A010E28` | — | 10 | `acre_mpl 100F9E80`, `pget_mpl 100FDD1C`, `rel_mpl 100FAE84`, `del_mpl 100FA69C` |
  | fixed mempool | `6A010F68` | — | 10 | none used |
  | mutex | `6A011080` | 0xE | 100 | `acre_mtx 100F9F58`, `tloc_mtx 100FC454`, `unl_mtx 100FC970` (ceiling checked against max pri) |
  | mailbox | `6A0115F8` | — | 60 | `acre_mbx 100F9DD8`, `snd_mbx 100FB41C`, `trcv_mbx 100FC630`, `prcv_mbx 100FDE5C`, `ref_mbx 100FABB0` |
  | event flag | `6A0119B8` | 0xC | 140 | `acre_flg 100F9D58`, `set_flg 100FB198`, `clr_flg 100FA390`, `twai_flg 100FC734`, `ref_flg 100FAB44` |
  | semaphore | `6A012048` | 0xA | 100 | `acre_sem 100F9FF8`, `sig_sem 100FB33C`, `twai_sem 100FC87C`, `ref_sem 100FACD8` |
  | task | `6A012758` | 0x44 | 100, pri 1..31 | `acre_tsk 100FA098`, `cre_tsk 100F96BE`, `act_tsk 100F9826`, `ext_tsk 100F97C6`, `dly_tsk 100FA728`, `chg_pri 100FD088`, `get_pri 100FAABC`, `rot_rdq 100FB104`, `ref_tsk 100FAD44`, `get_tid 100FD3C4` |
  | system | — | — | — | `get_tim 100FD3E8`/`set_tim 100FB314` (64-bit `0x6A014238`), `loc_cpu 100FDBA8`/`unl_cpu 100FC960`, `sns_ctx 100FB590`, `isig_tim 100FE17C` |

  Every object is created with **auto-ID (`acre_*`)** from C++ wrappers; nothing is statically configured except the limits.
- **[C] TCB** (`0x6A012758 + id·0x44`): +0 state (0xFFFE = no task), +4/+6 timeout-list links, +0x18 current priority, +0x1A initial priority, +0x1E wait state, +0x2C activation count, +0x34 timeout delta. Current task `0x6A0142C8`, next task `0x6A0142CC` [L], ready queues `0x6A014240` (31 × head/tail) [L], timeout delta list head `0x6A014234` [L], dispatch-disabled byte `0x6A01461D` [L].
- **[L] Scheduler internals:** `krn_ready_enqueue 0x100FC214`, `krn_ready_dequeue 0x100FC298`, `krn_timeout_enqueue 0x100FDA10`, `krn_timeout_dequeue 0x100FCB1C`, wait queues `0x100FDACC` (FIFO) / `0x100FDB20` (priority). `krn_ctx_invalid 0x100FA9CC` gives E_CTX.
- **[C] Tick:** FR int 24 → `0x100F2466` acks the timer (writes 0x1A to 0x4E) and calls `isig_tim` through the trap; `0x100F9AEC` increments the 64-bit system time by 1 (1 ms per tick [L]).
- **[C] Idle:** `krn_idle 0x100FA9F4` calls an empty hook `0x10541466`; it accounts for 450 M of the cov hits (the CPU is idle most of the time).
- **[L] Kernel init** is the tail of the `0x100FB644` split (`0x100FB6FC`, enter 0x90), which walks every table in the config block. The function list splits several kernel functions badly (`0x100FB644` = `sta_cyc` + init; `pget_mpl` = 14 four-byte pieces at `0x100FDD1C…0x100FDE5A`; `0x100F3EC8` 22 KB = data + code). The decomp session may want to fix these.

## 2. C++ OS layer (0x101AD000–0x101AF600, vtables 0x1057A674–0x1057AC38)

All kernel objects are wrapped in small C++ classes; the object's word 0 is the kernel ID. Abstract slots in the vtables point to `__pure_virtual_called 0x1057A1A0` [C]. Vtable slot layout (Softune/cfront): 8-byte entries `{s16 this-delta, fnptr}`, slot 1 = deleting destructor.

| Class | ctor / size / vtable | key methods [conf] |
|---|---|---|
| EventFlag | `101AE63C` 8 B `1057AAE4` | Set `101AE6BC` (355 callers), Clear `101AE6D4` (556), WaitOr `101AE6F4` (390), WaitAnd `101AE74A`, Get `101AE68E` [C] |
| Mutex | `101AEDC8` 8 B `1057ABEC` | Lock `101AEE1E` / Unlock `101AEE32` (164 pairs) [L] |
| Semaphore | `101AEF40` 8 B `1057AC14` | Wait `101AEFAE`, Signal `101AEF96`, GetCount `101AEFDC` [L] |
| OwnedLock | `101AD1F0` 0x18 B `1057A674` | Acquire `101AD26E` (205 callers; owner + semaphore, timeout `0x1057AC0C`), Release `101AD310` [L] |
| Mailbox | `101AE800` 8 B `1057AB1C` | Send `101AE854`, Receive `101AE8D4`, Poll `101AE936`, HasMessage `101AE996` [C/L] |
| Task | `101AF0A2` 0x14 B `1057AC38` | Create `101AF278`, Spawn `101AF0F6`, EntryTrampoline `101AF252`, Sleep `101AF08E`, Activate `101AF152`, StackOverflowCheck `101AF1BE` [C] |
| ActiveObject : Task | `101AEA14` 0x1C B `1057AB3C` | Run `101AEAE2`, Post `101AEAA6` (182 callers), mailbox at +0x14 [C] |
| EventLoopTask | (5 tasks) | Run `101AD0A6`: virtual init/+0x58/+0x60/+0x68 around an event flag at +8 [C] |
| Alarm / CyclicHandler | `101AE39E` / `101AE47A` | Create/Start/Stop `101AE3E4…`, `101AE500…`; kernel handler thunks `101AE460` / `101AE620` [C/L] |
| MemoryManager (singleton `0xC0009C6C`) | `101AEC12` | Alloc `101AEB58` (6 pools × 0x14 B, `pget_mpl`), Free `101AEBA0` [C] |
| InterruptManager (singleton `0xC0009C64`) | `101AE0E4` | Dispatch `101ADF6E`, Register `101ADF9A`, table `0xC0009BAC` [C] |
| CInterruptChain / CInterruptMultipleChainBase | `101ADC9C` / `101ADD58` (0x184 B) | Notify `101ADD0A` / `101ADDF8` (48 listeners), Regist `101ADEA2` (string "CInterruptMultipleChainBase::Regist Overflow") [C] |
| ObjectRegistry (singleton `0xC0008FA8`) | `101AD83C` | Lookup `101AD81C` (id < 256) [L] |

- **[C] Task object layout:** +0 kernel task id, +4 priority, +8 stack, +0xC stack size, +0x10 vtable, +0x14 mailbox (ActiveObject). `Task::Create` writes the canary **0x5AA55AA5** at the stack base; `Task::StackOverflowCheck` prints "Task Stack Overflow Check!! / Stack Overflow!! Task ID = %d, Priority = %d" [C].
- **[C] Message format** (`Mailbox::Send`): 0x18-byte ITRON `T_MSG_PRI`: +0 link, +4 msgpri (1 or 2 seen), +8 payload (a pointer to the message object; the message ID such as `0x600001` sits at payload+8 per the capture notes). `ActiveObject::Run` loops `Receive(this+0x14, &payload, *0x1057AB04)` then calls vtable slot 3 (Execute) with the payload.
- **[C] Probe (run2, cold boot to 450 M): 84 `Mailbox::Send`**: 27 → task 13, 17 → task 24, 24 → task 8 (direct sends from the CPUCOM receive path `0x1037CB2A`), 7 → task 4, 4 → task 2, 2 → task 28, 1 each → tasks 21, 53, 55.
- **Memory:** `operator new 0x101AEEBC` / `delete 0x101AEEDC` (the two most-called functions, 1895 and 2247 callers) both go to MemoryManager pool 2 [C]. A separate small C heap (`sbrk 0x1036C0E6`, 100 KB at `0xC001B4FC`; `free 0x1057A338`) serves the C library only [L].

## 3. Interrupts

- **[C] Vector table at TBR `0x10001C00`** (vector n at `TBR+0x3FC−4n`): 0 reset `0x100F03BE`; 14 `0x100F9C12` (calls the hook in `0x100FE3E0`); 24 OS tick `0x100F2466`; 63 delayed dispatch (inside the bad split at `0x100F3EC8`, at `0x100F9354`); 64 `int 0x40` service trap `0x100F98B2`; **16–23 and 25–61 = stubs `0x10540D20 + 0x28·(n−16)`** which call `InterruptManager::Dispatch(n−16)`; everything else is `0x100FA7B8`, which calls the exception hooks listed at `0x100FE428` and then hangs.
- **Registered handler objects** (`0xC0009BAC`, the sim prints them at the end of each run):

  | FR int | objects / vtable | handler | what [conf] |
  |---|---|---|---|
  | 16–23, 32–35 | 12, `106476AC` | `10521E7E` | external interrupts INT0–7/8–11, multi-listener; FR 18 = INT2 body CPU (378 hits) [L] |
  | 25, 26 | 2, `106471A8` | `1051E97E` | reload timers 1/2 (timer 0 = OS tick) [L]; same driver class gives the µs busy-wait `ReloadTimer::BusyWaitUs 0x1051E9A6` (6.4 M polls) |
  | 27–31 | 5, `10647814` | `105240D0` | UART 0–4 (status bits RDRF 0x10 / TDRE 0x08) [L] |
  | 36, 38, 40–45 | 1 (`8062A464`) | `103EB430` | image/display aggregator (sim README) [C] |
  | 39 | `10614DF8` | `104D530A` | `0x401C0000` microcode coprocessor, task 49 [L] |
  | 46 | `105F7168` | `104A70FE` | unknown [G] |
  | 47 | `105DE4A4` | `1038A402` | SD host (map-files) [C] |
  | 50, 51, 52 | 1 each | `10521B06`, `10522B82`, `1052192A` | `0x5C006000/0x5C003000/0x5C002000` timer blocks [G] |
  | 54–61 | 8, `1064748C` | `10520422` | 8-channel peripheral, status & 0x7F00 (DMA?) [G] |

  Entries 47+ of the sim's printout beyond FR 61 are not handlers (the table is 48 words).
- In the cov runs only FR 16, 18, 19, 34, 36, 38, 40, 41 and 47 fire (stub hits), plus the tick.

## 4. Tasks (idle, configured, card; `run1/log.txt`, RAM dump `run1/ram_c0.bin`)

The TCB dump's `this` is the task's C++ object; its vtable is at +0x10 and the task body is vtable slot 2. For ActiveObjects (slot 2 = `ActiveObject::Run`) the useful function is slot 3 (Execute). Priority 1 = highest.

| T | pri | body (slot 2) / Execute | identity [conf] |
|---|---|---|---|
| 1 | 1 | — | kernel/idle (no object) |
| 2 | 16 | AO / `10455D7C` | IndexProcessPipeService worker [L] |
| 3 | 16 | `10455AB6` | next to IndexProcessPipeService [G] |
| 4 | 20 | AO / `1044F8A4` | unknown service (ctor `1044EB8E`) [G] |
| 5 | 20 | AO / `1048AD8A` | CaptureCommand [L] |
| 6 | 20 | `1042039C` | unknown, flag 0x13 [G] |
| 7 | 6 | `1037D7CC` | CPUCOM side task [G] |
| 8 | 7 | `1037CC40` | CPUCOM message task: own Mailbox, fed by `0x1037CB2A` [L] |
| 9–32 | 13–19 | AO | image pipe services: 11 BayerFrameOperation [G], 12 Blk400DService, 14 YccService (msgs 0x600001/2) [L], 15 DpcService [L], 16 FRes [G], 17 ResizerService, 18 JpegCodecService (0xC00001–7), 19 (0xC0000x, 0x300000x) [G], 21 capture/AE module (0x708001 → event 0x3020001) [L], 22 ShootingInfo [G], 23 Suppre [G], 24 ImgProcService, 26 pre-stage (0x608001) [L], 28 StoreImage (0x800001–9) [L], 29 DigitalFilterService (0x1100001–4), 30 IndexPipe [G], 31 TrackObjectPipeService (0x4000001–3) [L], 32 FaceDetectPipeService [L]; 9, 10, 13, 20, 25, 27 unknown |
| 33 | 12 | `103E2D10` | BackEndService (0xF00001/2) |
| 34 | 16 | AO / `103D31E6` | BackEndContractor [L] |
| 35, 37 | 16, 14 | AO `104DF7A2`, `104DDE5E` | Movie [L]/[G] |
| 36 | 18 | `1041EC90` | TempSensorTask |
| 38 | 14 | `104EACF8` | ContrastAfService [L] |
| 39, 40 | 10, 6 | `1040F144`, `103F6E5A` (0xD00001/5) | capture side tasks [G] |
| 41 | 9 | `10400DD2` | CaptureProcess (flag 0x3C) [L] |
| 42 | 14 | `10397558` | ScreenControl [L] |
| 43 | 11 | `1039F736` | key manager loop [L] |
| 44, 51 | 18, 16 | AO `104873E4`, `104882E4` | PlaybackService [L]/[G] |
| 45, 46, 47 | 16 | `1046C3D8`, `1050C7AC`, `10509CEC` | playback / PlaybackMovie [G] |
| 48 | 14 | `1048C392` | BoardTest ("BOARD TEST START") [L] |
| 49 | 14 | AO `104D535C` | `0x401C0000` coprocessor (FR 39) [L] |
| 50 | 14 | `104F11B0` | AudioService [L] |
| 52 | 16 | EventLoopTask | App (ctor `0x10247D40` = App::App in another agent's names) [L] |
| 53 | 9 | AO `1049E4D8` | camera-control side [G] |
| 54 | 16 | `104A3878` | version/PC request server (flag 0x56) [L] |
| 55 | 9 | `1049F00E` | boot settings routine (camera-control object) [C] |
| 56 | 22 | `104C0B16` | lowest priority, unknown [G] |
| 57 | 18 | `104BBF64` | near the USB factory classes [G] |
| 58, 60, 65, 66 | 14–16 | EventLoopTask | ctors `102CEE64`, `104C4D16`, `104C1EC8`, `104A5864` [G] |
| 59 | 16 | `1026A44E` | unknown [G] |
| 61–64 | 16 | `104C8454`, `104CC092`, `104C62AE`, `104C5BBC` | file / dust-reduction side [G] |

65 tasks exist at idle (the README's "55" was an earlier boot stage).

## 5. C runtime (Softune library, 0x10575B24–0x1057A1F8)

- **[C] mem/str:** `memset 10576EE0`, `bzero 1057A18A`, `memcmp 10576EC6`, `memcpy 10579CF4` (libc-internal), `memmove 1057A478`, `strlen 10577BA8`, `strcpy 10577B9A`, `strncpy 10577BFA`, `strcat 10577B6C`, `strncat 10577BB8`, `strcmp 10577B86`, `strncmp 10577BDC`, `strstr 10577C1A`.
- **printf family:** `sprintf 10577802` [C] (179 callers), `vsprintf 10577DD4` [L], one-conversion formatter `10577E68` [L], a 2.4 KB full formatter `10578078` with 64-bit and double support [G]. `strtol 10577CE2` / `strtoul 10577D6C` [L] (errno `0xC0008FA0`), `rand`/`srand` `105777AA/D6` [L].
- **Soft-float (no FPU):** `__addd/__subd/__muld/__divd/__cmpd`, `__addf/__subf/__mulf/__divf/__cmpf`, `__itod/__utod/__itof/__utof/__dtoi/__dtou/__ftoi/__ftou/__ftod/__dtof` [L], 64-bit integer helpers [C/L]. **There are no 32-bit division helper calls**: Softune inlines `div0s/div1×32/div2/div3/div4s` (≈1,540 inline divisions).
- **C++ runtime:** `operator new/delete` (+ `[]` versions), `__vec_new 1057A01A`, `__vec_delete 1057A0E0`, static-destructor list (`__register_global_dtor 1057A1EA`, 249 callers; list `0xC006CD4C`; `__call_global_dtors 1057A1AE`), deleting-dtor tails `1036C8EA`/`1036CB10`, `__pure_virtual_called 1057A1A0` [C]. Function-local statics use the pattern "guard word → ctor → `__register_global_dtor`" (MemoryManager, InterruptManager, ObjectRegistry).
- **Debug output [C]:** `dbg_printf 101AF3D4` (66 callers) = `vsprintf` into a 256-byte stack buffer → `dbg_puts 101AF3A2` (LF→CRLF) → `dbg_uart_putc 101AF36A` on **UART 0 at I/O 0x60** (init `101AF310`, baud reload 0x2BE). `dbg_assert_printf 101AF41E` prefixes "Assertion Failed! --- ". Empty stubs `101AF488` and `10559662` (94 callers in the RTFS/USB code) swallow other logging. Confirmed in the sim (run2, cold boot): the emulator logs `SIO0 pc=101AF384: [Scheduler] Handshake NG!!` (the write in `dbg_uart_putc`).

## Open questions

- Payload layout of the messages (payload+8 = message ID, per capture notes): a probe on each Execute entry with a memory read would give a full task × message-ID table.
- Slots 3+ of the abstract interfaces `Iface_1057A918/980/970/8F8/76C` (names are placeholders); which subsystems implement them.
- FR 46, 50–52, 54–61 hardware identity; vector 63 dispatcher body (bad split at `0x100F3EC8`).
- Which code calls `Task::StackOverflowCheck` (no direct callers: function pointer, probably a debug menu).
- `get_mpl` vs `pget_mpl`: no wait path found in the pieces, so `pget_mpl` [L].

## Seen elsewhere

- `0x1036C148…0x1036CDA0`: tiny inline accessors/ctors of value types (word 0 / word 4 getters with 349 and 233 callers; map-ui has `Point`).
- `0x101B0000–0x101B9000`: font/graphics/UI component library (hot in cov: `101B1B22`, `101B26E4`, `101B1926`).
- `0x1054F000–0x10575000`: RTFS file system (map-files names `rtfs_*`).
- `0x10540000–0x10540C40`: one-shot hardware init sequence run at boot (12/12 scenarios, 1 hit each), next to the interrupt stubs.
- `0x104D53CA` copies 64 KB microcode `0x10604DC0` → `0x6A000000` (FR 39 coprocessor).
- Name aliases with map-play: `MemPoolTable_*` = `MemoryManager::*`, `dly_tsk_ms` = `Task::Sleep`, `ActiveObject::ReceiveMsg` = `Mailbox::Receive`, `ActiveObject::TaskEntry` = `Task::EntryTrampoline`.
