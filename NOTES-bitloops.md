# BitSerial (branch bitloops)

Entry: `BitSerial.transform(classes, seed)`.

Design
- Per method: linear simulation of stack/local frame types (no class loading); states recorded before each insn.
- Chain = run of plain pushes (ILOAD/LLOAD/constants) and IADD/ISUB/INEG/IAND/IOR/IXOR (or L-forms) of one width, no
  referenced labels in between. Operands below the run on the stack are taken as external leaves.
  Candidate ends: every point where one expression root remains; seed picks the longest or a random one, and skips ~1/4.
- Ops are removed; leaves are spilled to fresh locals (slots from old maxLocals, shuffled layout), then ONE loop
  computes every op per bit with a carry/borrow local per ADD/SUB/NEG. Loop header gets a F_NEW frame (orig locals + new typed locals,
  stack below the chain). Methods with uninitialized objects in state, JSR/RET, or non-expanded frames are left alone.
- Seed variation: top-test vs bottom-test loop, counter origin (multiple of 32/64), carry-free chains run in either
  direction with an odd-multiplier position permutation, bit extraction form, result deposit op (or/xor/add).

Tests: BitSerialTest (behavior over BitMath + VmMath, 12 seeds, composition with Lowering/KeyThreading in 8 orders, determinism).
Known limits: no IMUL (needs nested loops), no shifts/conversions; only plain-push operands merge; a chain
inside a bytecode region is never merged across labels that are jump/try targets.
