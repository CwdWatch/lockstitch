# VM hardening (branch vmh)

Order is now BitSerial > Lowering(seed) > KeyThreading(MBA) > ConstantScramble (`Lockstitch.protect`). BitSerial output
is lowered as is (all its loops use locals, IINC, shifts, masks, GOTO, int compares). The generated interpreter is added to
the result after the passes.

## Runtime
- `StackVm` is a template, never shipped in randomized mode. `VmRuntime.generate` copies it with ASM: opcode bytes are a seeded
  permutation (tableswitch -> lookupswitch), constants G/M1/M2 are seeded, every `X`/`XL`/`T` call site is retargeted to a
  random MBA xor / opaque-true variant, unreachable methods and fields are dropped, members get random names, class name is random.
- `Lowering.transform(classes)` = unrandomized mode (template interpreter, fixed opcodes, no decoys) for tests.
  `transform(classes, seed)` = randomized.

## Stream
- Plain stream (`Lowering.lower`): canonical opcode byte, 4-byte LE operand for operand ops (PUSHL: 8 bytes), absolute targets.
  Falling into a jump target goes through an explicit JMP.
- `VmRuntime.encrypt`: rolling key `rk`. Every opcode byte / operand is xored with parts of `rk`; after each handler
  `rk = step(rk, opcodeByte, operand)`. Jump/call targets and method entries restart with `at(seed, pc)`; CALL saves the
  continuation key with the return pc, RET restores it. Decrypted values go through MBA xor variants; `rk` updates use MBA xors.
- Stub passes: chunks of the stream (string constants <= 60000 UTF bytes, joined with `concat`), entry ^ high half of seed, args,
  and the 64-bit seed as `L1 ^ (salt * mul)` (three long literals, scattered later by ConstantScramble). Wrong seed or any changed byte
  gives garbage or an exception (top-level RET also checks its argument count).

## Decoys
- 8 plain decoy shapes + 4 call shapes in the template; the generator makes 20-45 extra copies (mutated operators) under unused
  opcode bytes, so the switch has 2-3x the real handlers. Call shapes call real public static (I)I, (II)I, (J)J, (JJ)J lowered methods.
- Real handlers carry `if (!T(..)) junk` opaque predicates. Variants (tested on edge values and 600x600 exhaustive small range):
  x(x+1) even; squares mod 8 in {0,1,4}; 3 | z^3-z for z<2^16; x^2 != 7y^2-1 (not a square mod 8); odd stays odd through ARX;
  MBA identities of or/and/xor.
- Streams: one source instruction in 14 is preceded by an opaque-false VM branch (x(x+1)&1 or x*x&7 == 2,3,5,6,7) to a dead block of
  decoy ops, a VM CALL into a real lowered method with plausible arguments, and a RET n.

## Limits
- KeyThreading leaves lowered stubs alone, so the live key does not feed the stream seed; the seed is only scattered constants.
- Predicate and MBA variants are helper methods, not inlined; a reader sees `x(a,b)` calls whose bodies are MBAs.
- Opcode/operand sizes are fixed (5 bytes per operand op), so streams are larger than the old varint stream.
- Decoy call targets must be public static methods in public classes.
