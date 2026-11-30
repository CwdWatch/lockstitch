# MBA / key-flow notes

## Design
- `Mba`: expression trees (Var/Const/Bin), seeded linear MBA identities from the null space of random bitwise
  truth tables (targets add/sub/xor/and/or; 2 or 3 variables; coefficient of the target is +-1), invertible
  maps mod 2^64 (`Perm`: a0+a1x+a2x^2, a1 odd, a2 even; inverse by bit lifting). `Mba.transform(classes, seed)`
  rewrites int/long add/sub/xor/and/or via scratch locals above maxLocals (no frame edits needed).
- `IntegralConstants.decoder`: constant = outer affine map of an MBA(stored literal, key, noise); the literal is
  the polynomial preimage. Wrong key gives a different constant (kind is xor/add/sub, injective in the key).
- `KeyFlow`: per basic block key. Edge fix-ups (xor / affine / MBA decode) at goto, fallthrough, and trampolines
  (frame copied from the target's frame) for conditional jumps and switch cases. Handlers rebuild their key from
  a never-modified base local. Entry maps the incoming key to the entry block's key.
  Flat (single key) fallback: JSR/RET, jump target without frame, or estimated size > 40000 (then also light decoders).
- `KeyThreading.transform(classes, seed, lowered, mba)`; 2- and 3-arg forms use mba=false.
  Call keys are decoded from the block key, so a wrong key propagates across methods.

## Tests (31 pass, -Xverify:all)
MbaTest (exhaustive 5-bit identities, perms, decoder), KeyFlowTest, MbaCompositionTest (11 pipelines with
Lowering/KeyThreading/Mba in various orders over VmMath and FlowMix), existing tests (IntegralConstantsTest updated:
decoded wide literal is no longer key-xor).

## Known limits
- Code size: roughly 5-8x growth on small methods; large methods fall back to light/flat mode; a method that still
  exceeds 64KB will fail at class writing.
- Stored literal and fix-up constants are not hidden beyond the MBA/polynomial wrapping; a symbolic simplifier can undo them.
- Handlers only check the base key, not the throwing block.
- Mba.transform arithmetic budget: stops rewriting at 12000 instructions per method.
