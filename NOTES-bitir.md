# bitir worker notes

## Design
- `lockstitch.ir.Graph`: hash-consed single-bit DAG (CONST/INPUT/NOT/AND/OR/XOR) with folding.
  With a seeded `Random`, XOR gates are randomly rewritten into AND/OR/NOT forms.
- `Bits`: vector arithmetic (add/sub/neg/mul, const and variable shifts, conversions) on 32/64-bit vectors.
- `Lift`: straight-line int/long runs (empty entry stack) -> graph. Inputs are int locals and halves of long locals.
  Throws `Lift.Unsupported` (opcode not handled, graph too big).
- `Lower`: bit-sliced codegen. Gates with the same op and operand words go into one word op
  (second operand rotated so lanes align); junk lanes are masked on assembly. Temps recycled by last use.
  Uses only inline DUP/SWAP/shift ops, no calls.
- `ConstantScramble.transform(classes, seed)`: per frame-free stretch, a pool of random int locals
  (slots >= original maxLocals, never in frames, so frames stay valid) is initialised just before its first
  constant. Each constant bit = XOR of 3-4 pool cells (per-word lane rotations); pool solved by GF(2)
  elimination, free cells stay random decoys. Reassembly goes through Graph + Lower. Max 8 int-units per pool.
  Covers ICONST/BIPUSH/SIPUSH/LDC int/long/LCONST. IINC and switch keys untouched. Class version < 51 skipped.

## Tests
- `LiftLowerTest`: 400 random programs lift->lower equivalence (verified loading); graph simplification.
- `ConstantScrambleTest`: VmMath + key fixtures over edge inputs; determinism/seed variance;
  composition with Lowering and KeyThreading in both orders (incl. 3-pass); real classes verify.

## Known limits
- Code growth is large (~8x class size on lockstitch's own classes). Per method cap: ~12000 added insns, then constants are left alone.
- Small rotation/mask constants appear in the reassembly code itself.
- Lift/Lower is not wired into a general block rewriter; only ConstantScramble uses it.
- Lift of IMUL / long arithmetic gives big graphs (ripple adders); callers should cap `maxNodes`.
