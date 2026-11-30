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
Follow-up: IMUL/LMUL and constant-count shifts. Operations needing whole operands (multiply, right shifts) become
separate "stages" (lower()): the operand subtrees are computed into word locals first, then a shift-and-add nested loop
(multiply, serial adder inside) or a clamp/mask shift loop runs. Left shifts stay inline (bits of the operand are
deposited in a word local, bit i reads bit i-k). Chains now include IMUL and shifts by a constant push.
All typed locals are zeroed up front, so every loop head shares one frame.
Known limits: variable shift counts and conversions are not handled; Lowering after BitSerial can exceed its stream
limit and a second BitSerial pass can exceed method size; only plain-push operands merge; a chain
inside a bytecode region is never merged across labels that are jump/try targets.
