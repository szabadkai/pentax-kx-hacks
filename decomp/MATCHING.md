# Matching guide (K-x fw 1.03, Softune fcc911s V65L05)

How to write C/C++ that compiles to the firmware's exact bytes, and what has worked so far.

## Loop

```
./kx fn 0x1054B6D0           # the target: Softune asm of the firmware function, with labels
$EDITOR src/<file>.cpp       # write the source, headed by @fw lines (see README.md)
./kx match <file>            # compile alone, link at its address, byte- and instruction-diff (~3 s)
./kx infer <file>            # once only externs differ: read their addresses from the firmware
./kx match <file>            # must say BYTE MATCH / MATCH for every section
```

- `analysis/functions.txt` gives each function's start, end, size and how it was found.
- `ldi:32 0x0,rN` in our column means the extern isn't in `symbols.txt` yet, so run `infer`.
- Only `./kx build` (the full image) is final; it's run centrally.
- In parallel work, use only `match`, `infer` and `fn`, and touch only your own `src/` files.

## Compiler facts

- **Options:** `-O4 -K SPEED -K LONGADDRESS` (the default). `--suppress_vtbl` and `--force_vtbl` go in `@fw opts`.
- **Function alignment:** firmware functions are 2-aligned. `cbuild` rewrites `.align 4` in code; nothing to do in source.
- **Emission order:**
  - Code: functions come out in source order, but inline virtual copies come out early.
  - Data: in reverse definition order.
  - Vtables: an order we can't control. That's why each class's vtable sits in its own file (see below).
- **Soft float:** `double` goes through `__muld`, `__cmpd`, `__itod` and similar helpers (all in `symbols.txt`).
- **Literals as written by Pentax:** π is `3.1415926538` (not the full-precision value). `1.0/2147483647.0` is the `rand()` scale.

## C++ (EC++)

- **Object layout:** data members first, vptr **last**. Vtable layout is `{0,0,0,first_virtual,...}` (16 bytes for one virtual function). A virtual destructor takes a flag in r5; bit 0 means "call operator delete" (the code is `LSL2 #15,R5; BP`).
- **A class whose virtual functions are all inline** emits its vtable plus an out-of-line copy in every file that uses it. In the file that owns them, use `--force_vtbl` with `@fw const <vtable addr>`; everywhere else use `--suppress_vtbl`.
- **Placement:** one `@fw code` section per file. A file can hold several functions only if they are consecutive in the firmware, in the same order. Otherwise split files and share a header.
- **Inlining:** an inline (in-class) destructor or constructor is inlined into callers, as the firmware does. Defined out of line, it becomes a call.
- **Function-local statics** (`static T s;` in a function) produce a guard word plus the object in RAM, and an INIT record for destruction. Pin their addresses with `/* @fw ram LS_0=0x... _s_name__L0__Func__Fv=0x... LS_1=0x... */`, reading the addresses from the firmware's `LDI:32`s.

## More compiler facts (from the colour and Cross Process work)

- **Vtable order:** Softune writes a file's const in reverse, while Pentax's objects have vtables in definition order. So give each destructor copy plus its vtable its own file. A class with two vtables (multiple inheritance) can't be matched in one file.
- **Multiple inheritance works.** Vtable entries are `{short delta, short 0, fn}`. A secondary vtable starts `{4,0,0}`, and its thunked entries carry delta -4.
- **Keeping a class's vtable out of a file:** make a non-inline virtual the key function. Declare `Run` first in the class; in the file that defines `Run`, declare the destructor first instead.
- **`--suppress_vtbl`** also drops the out-of-line copies of inline destructors. The default emits every all-inline class in the translation unit, even unused ones.
- **Data-only references:** a symbol referenced only from data (a vtable slot, a function pointer in a table) gets no `.global` line, so cbuild won't import it. Add an explicit `extern "C" char name[];`.
- **Kernel calls:**
  - `#pragma realos` makes the V65 code generator inline uITRON-4 calls as `LDI:32 #__kernel_get_tim,R12; INT #0x40; NOP`. This is the mechanism behind all of the firmware's `INT #0x40` sites.
  - Don't use `-K REALOS`: it switches to the older cpcom V60L09.
- **String order:** `-varorder normal` (in `@fw opts`) emits string literals and data in source order. Literals aren't pooled.
- **Two words stored through R4** (`ST Rx,@R4; LDI #4,R13; ST Rx,@(R13,R4)`, with R4 = &t) only come from a volatile pointer: `volatile UW *pt=(UW*)&t; *pt++=0; *pt=0;`.
- **Jump-table entries that share a body:** write the duplicate body out under each case. The compiler merges identical tails but keeps the table entry. `case 1: default:` drops the entry and falls back to a compare chain.
- **Near calls:** a call only shrinks to the 2-byte relative `CALL` when caller and callee are in the same file and section. Within a single file, free functions are emitted before member functions.
- **`abs(x) % N`** gives the firmware's DIV-step sequence.
- **Constant reuse:** giving an earlier store a different type (an `unsigned short` field against a `short`) stops the compiler reusing a loaded constant.
- **Local array initialisers:** `unsigned short g[9] = {...}` compiles to immediate stores and also writes the initializer image to const. The firmware has that image too, so the file needs an `@fw const`.
- **Copy loops:** a 6-element ushort copy loop unrolls by 3. A struct assignment compiles to a byte loop instead.
- **Byte tests:** `if (s->u8field)` loads into r12. If the firmware uses r0–r3, the value went through a local: `u8 on = s->f; if (on)`. For `a || b`, write `on = a; if (!on) on = b; if (on)`.
- **Sub-struct base:** a pointer local (`Levels *lv = &arg->m_26`) reproduces `LDI #off; ADDN` followed by small offsets. Direct fields give `@(R13,Rbase)` instead.
- **Call arguments:** putting an argument in a local first fixed evaluation order and removed a spill.
- **Loop counters:**
  - A `BC` loop test with a u8 counter means compare against `9u`.
  - Unrolled loops without `EXTUB` need an `int` counter.
  - Use a fresh counter variable for each loop.
- **Sums:** a cast like `(unsigned)(…)` changes how the compiler reassociates a sum.
- **Options that change nothing here:** `-O2`, `-O3` and `-O4` give identical code, and the `-K` options SCHEDULE, NOUNROLL, NOALIAS and EOPT have no effect.
- **Duplicate-vtable warnings** (W1327L) at link time are expected: several files carry their own copy of the same small class, as the firmware does.
- **Run `./kx infer` only after the instructions line up.** It reads the immediate of each relocated `LDI:32`; on misaligned code it writes wrong addresses.

## Source style that matched (Pentax habits)

- Separate named members rather than arrays (an array member calls `___vec_new` instead of inlining).
- Tables filled through a pointer local: `p = &m_preset0; p->a = ...; p->b = ...;`.
- Big `switch` statements with `break`, case bodies in the firmware's order. `default` can share a body with an explicit case (`case 21: default:`).
- Register allocation follows declaration and use order. If registers come out swapped, reorder locals or uses before restructuring.

## Status

| File | Firmware | What |
|---|---|---|
| `xp_get_curves.c` | 0x1054B6A8 | Recipe curve getter |
| `get_image_size.c` | 0x103D22FC + table 0x105E76E0 | Image size switch |
| `crossprocess.cpp` | 0x1054B7B2 (ctor + dtor) + vtable 0x1064C1E4 | CCrossProcess |
| `crossprocess_recipe.cpp` | 0x1054BB52 + vtable 0x1064C1D4 | ~CCrossProcessRecipe |
| `crossprocess_third.cpp` | 0x1054BB72 + vtable 0x1064C1F4 | Third class dtor |
| `crossprocess_get.cpp` | 0x1054AE0E | Singleton accessor (function-local static) |
| `crossprocess_gauss.cpp` | 0x1054B6D0 | Box-Muller N(0,1) pair |
| `colormath_103C1180.c`, `_103C1228.c` | 0x103C1180, 0x103C1228–0x103C14CE | 3x3 helpers: Q13 multiply, u16/8192, RGB↔YCbCr, Q8 multiply |
| `colormath_103C41FE.c` | 0x103C41FE + table 0x105E4B10 | Matrix index → descriptor (index 5 → descriptor 7) |
| `color_*.cpp` (54 files) | 0x103C05B4–0x103C4BD6 | Colour-stage classes: dtors + vtables, ctor/Init/Prepare/Finish, Run, getters/setters (109 functions) |

**Open:**
- `CCrossProcess::Select` 0x1054AE46 (`work/crossprocess_main.cpp`, 88.5%): register allocation. The final form has to be one file covering 0x1054AE46–0x1054B7B2 (`attic/crossprocess_main_tu.cpp`) so the Gauss calls come out short.
- `color_103C45A0` (`work/`, 94.9%): R1 against R12 in the second gain multiply.
- `0x103C4246` (`work/colormath_103C41FE.attempt.c`, 97.5%): the order of the level sum.
- `0x103C411A` (72.7%): the compiler merges three identical tails that the firmware keeps apart. It must share a file with 41FE.
- `0x103C0DC0` colour setup Run (93%, `work/colormath_103C0DC0.attempt_93pct.cpp`): zero-constant registers. It needs one file covering 0x103C0DC0–0x103C14CE, because the helpers are called with near `CALL:D`.
