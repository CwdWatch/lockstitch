# lockstitch — next steps for the StackVm pass

## Context

lockstitch rewrites Java bytecode with ASM (asm-tree 9.11.1), targeting Java 17. The
existing pass, `KeyThreading`, threads a 32-bit key through application calls and uses the
live key to reconstruct integer/long constants (`IntegralConstants`). The JARs it
transforms are artifacts we produce for a puzzle / CTF toolchain.

This document covers the next pass: a stack-machine interpreter (`StackVm`) plus the pass
that lowers selected method bodies into its instruction stream.

## Current state

`src/main/java/lockstitch/StackVm.java` (committed, `1be5da7`)

- 24 opcodes: NOP, PUSH, POP, DUP, LOAD, STORE, ADD, SUB, MUL, AND, OR, XOR, SHL, SHR,
  USHR, EQ, LT, GT, JMP, JZ, JNZ, CALL, RET, HALT.
- Every instruction is an opcode byte followed by exactly one LEB128 operand. Opcodes that
  need no operand still carry one; encode it as 0.
- PUSH / LOAD / STORE payloads are zigzag-encoded signed values. Branch and call targets
  and the RET argument count are unsigned absolute byte offsets.
- Stack is `long[]`. `fp` addresses the frame; arguments from the caller sit at
  `fp-1, fp-2, ...`. CALL saves `pc` and `fp` into `int[] retPcs` / `int[] savedFps`.
  `RET n` pops the result, drops the frame and n arguments, then pushes the result. A RET
  with no saved frame returns from `run()`.
- No explicit bounds checks: JVM array checks surface bad streams as
  `ArrayIndexOutOfBoundsException`. Shift counts use Java `long` masking (low 6 bits).

`src/test/java/lockstitch/StackVmTest.java` — arithmetic, a taken/not-taken branch, and
recursive factorial through the saved-frame arrays.

## Known gaps — decide before task 4

1. **No way to reserve locals.** At entry `sp == fp`, so a positive `LOAD`/`STORE` offset
   addresses the same slots the operand stack uses. Add an `ENTER n` opcode that sets
   `sp = fp + n` as the callee prologue. Do this first: opcode values are baked into every
   encoded stream, so append new opcodes rather than renumbering existing ones.
2. **`int` vs `long` semantics.** `long[]` arithmetic with 6-bit shift masking is `long`
   semantics. Either add truncating `int` opcodes or restrict eligibility to methods with
   no `int` locals or operands. Undecided means silent wrong answers, not crashes.

## Tasks, in order

### 1. `ENTER` opcode

Append `ENTER = 24` to `StackVm`. Its case reads the varint and sets `sp = fp + n`.
Acceptance: a test whose callee takes one argument and uses two locals above `fp` via
positive offsets, returning a correct result. `./gradlew test` green.

### 2. Eligibility filter

A static predicate over `MethodNode` that decides whether a body may be lowered. Exclude:
`<init>`, `<clinit>`, native and abstract methods, bodies with a non-empty
`tryCatchBlocks`, any `MONITORENTER`/`MONITOREXIT`, `INVOKEDYNAMIC`, `JSR`/`RET`, and
`INVOKESPECIAL` to a superclass method. Also exclude until gap 2 is decided.

### 3. Pipeline wiring

Add the lowering stage inside `Lockstitch.transform` and run it **before**
`KeyThreading.transform`. `KeyThreading` must skip methods that were lowered: a lowered
body is a single static call with no control flow left to thread a key through. Keep the
original ABI callable from unmodified call sites.

### 4. Lowering pass

`MethodNode` (read with `EXPAND_FRAMES`) to instruction stream:

- slot map from `FrameNode.local`, remembering that the expanded list omits the implicit
  second slot of `long`/`double` (an explicit `TOP` is its own slot)
- label to `pc` table, patched on a second pass so branch targets resolve
- operand stack depth tracked from the frame nodes
- rewritten method body is one basic block with no frame nodes and no handlers

Acceptance: a fixture with three methods (arithmetic, a loop, a static call) where the
original and the lowered version produce identical results, and the transformed class
loads under `-Xverify:all`.

## Constraints

- Java 17; ASM `asm-tree` 9.11.1; JUnit 5.
- `./gradlew test` must pass.
- Do not change `KeyThreading` / `IntegralConstants` behavior for non-lowered methods.
- Do not change existing opcode numbering; append new opcodes.
- Do one task per change, with its acceptance test, before starting the next.

## Verify

```sh
./gradlew test
./gradlew run --args="input.jar output.jar 12345"
```

## Reporting

Read `StackVm.java` and `StackVmTest.java` before starting. Report only what changed and
the test results; do not restate this document.
