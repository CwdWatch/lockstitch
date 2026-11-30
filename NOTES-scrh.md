# ConstantScramble (branch scrh)

## Design
- Per frame-free stretch, pools of up to 12 int-units share one set of pool locals (beyond maxLocals, so frames stay valid).
  Every constant bit is the XOR of 3 bits from 3 different pool words, each word rotated as a whole by a seeded
  amount; GF(2) elimination chooses the pool words (free cells stay random decoys). Built through
  `ir.Graph` -> `ir.Lower`, so each bit depends on three cells.
- No layout constants: `Lower.emit(result, firstTemp, Counts)` takes a callback for rotation/shift counts.
  ConstantScramble answers with count locals (6 random ints per stretch): a cell, a xor/add/sub of two cells
  whose low 5 bits equal the needed count, or a cell plus a random literal. `INEG` gives 32-d for the right shift.
  `Graph.uniform(form)` keeps one XOR form per constant so lanes stay aligned and no masks are needed.
  Left: uniform `ICONST_M1 ^` for NOT and `32`/`0xFFFFFFFF` for long assembly.
- Pool and count cells are plain `LDC int` literals stored to locals. Run BEFORE KeyThreading and its
  IntegralConstants encodes them as key-decoded MBA expressions: no key hook needed.
  Wrong entry key => keyed methods compute other values (tested on FlowMix).
- Repeated value in a stretch (max 4): built once, `DUP; xSTORE cache`, later uses load it.
- Budget 4000 added insns per method (was 12000). Pool density 0.4 cells per unit.
- `Graph.uniform` and `Lower.Counts` are the only ir changes; old call sites are unchanged.

## Size (VmMath.class, seed 7, Lowering > BitSerial > [Scramble] > KeyThreading)
pipeline without scramble 2023; scramble last 11190 (5.5x); scramble before KeyThreading 7782 (3.85x of the
no-scramble pipeline; 5.2x of the 1506 original).

## Limits
- `Lockstitch.protect` still runs ConstantScramble last; moving it before KeyThreading is a one-line change there (not my file).
- Methods that KeyThreading skips (lowered VM entry methods) keep plain pool literals.
- A solver that knows the GF(2) structure can still recover constants from the pool values; the key encoding is what stops it.
