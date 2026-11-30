# ConstantScramble rewrite (branch scrh)

## Design
- Per frame-free stretch: 4 int cells and 4 long cells (locals beyond maxLocals, so frames stay valid).
  Cell 0 is a literal; cell i is a seeded formula over cells < i plus a random literal. Literals alone do not
  give the cell values; the chain must be run.
- Constant = `T(cells) fin literal`. T in {a, a^b, a+b, a-b, rotl(a,r), rotl(a,r)^b, a*b, rotl(a,r)+b};
  fin in {xor, add, sub, reverse sub}; the literal is solved. Rotation count is a whole cell
  (`n << n2 | n >>> -n2`), so there is no shift or mask constant in the code. Forms whose T has few or many
  set bits are rejected, so the literal never equals the constant.
- Values used twice in a stretch are computed once and cached in a local (max 4 per stretch).
- Budget: 3000 added insns per method (was 12000); pool is shared by every constant in the stretch.
- `lockstitch/ir/**` (Graph, Lift, Lower, Bits) is unchanged and no longer used by the pipeline.

## Effect
VmMath.class after the full pipeline (seed 7): 92477 -> 3344 bytes; out.jar 37701 -> 5470 bytes.
Test: growth on four of lockstitch's own classes is under 2.5x.

## Limits
- Pool seeds are literals in the code; with no key hook an attacker can evaluate the chain statically
  (a constant folder recovers every constant). Binding cells to the KeyThreading key needs the key slot and its
  value at each site from KeyThreading (not exposed); the key value changes per block, so it cannot be guessed here.
- Every form is plain int/long arithmetic; symbolic simplification recovers constants.
- The VM bytecode string constant is not touched (not an integral constant).
