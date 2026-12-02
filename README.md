<p align="center"><img src="docs/logo.svg" width="128" alt="lockstitch logo"></p>

# lockstitch

lockstitch is a Java bytecode obfuscator. It reads a JAR and writes a JAR whose classes
behave identically but are much harder to read.

lockstitch uses no bytecode tricks. It does not rely on decompiler bugs, invalid
attributes, malformed class files, or anything else a tool update could fix. Every output
class passes the JVM's full verifier (`-Xverify:all`). The protection comes from old-school
fundamentals and mathematics: virtual machines, mixed boolean-arithmetic (MBA), bit-level
arithmetic, and keys threaded through the program's control flow.

## Usage

```sh
./gradlew fatJar
java -jar build/libs/lockstitch.jar [--seed N] [--passes bitserial,vm,scramble,keys] \
    [--annotated-only] [--verbose] input.jar output.jar
```

- `--seed` makes the output reproducible. Without it, a random seed is used and printed.
  Reusing that seed with the same input bytes and options produces a byte-identical JAR.
- `--passes` picks passes. They always run in the order below.
- `--annotated-only` transforms only methods marked `@lockstitch.Obfuscate`.

Per-method control:

```java
@Obfuscate                          // all passes
static int check(long key) { ... }

@Obfuscate(passes = {"vm", "keys"}) // only these passes
static int hash(int x) { ... }

@Exclude                            // never touched
static void hotLoop() { ... }
```

Both annotations have CLASS retention and are removed from the output. They can also be put
on a class.

## Passes

They run in this order. The examples below show one method,
[`VmMath.mix`](src/test/java/lockstitch/fixtures/VmMath.java), after each pass alone
(seed 7, decompiled with CFR 0.152).

```java
public static int mix(int a, int b) {
    int x = a * 31 + b;
    x ^= x >>> 7;
    x += x << 3;
    return (x >> 2) - (b & 0xFF);
}
```

### 1. Bit loops (`bitserial`)

Each integer `+ - * & | ^`, negation and shift becomes a loop that computes the result one
bit at a time, with the carry in a local. A chain of operations in a row merges into one
loop. Each closed chain lives in a deterministic private synthetic helper, so large source
methods do not collect all of the generated loop code. The seed picks the loop shape, the
counter encoding and the bit order.

```java
for (n13 = -31425; n13 != -31457; n13 += -1) {   // a * 31: one step per multiplier bit
    int n15 = n13 * 3 + 20 & 0x1F;
    n9 = -(n6 << 31 - n15 >>> 31) & n7 << n15;
    n12 = 0;
    n10 = n15 + -11552;
    do {                                           // serial adder
        n4 = n10++;
        n3 = n9 >>> n4 & 1;
        n2 = n14 << 31 - n4 >>> 31;
        n = n2 ^ n3;
        int n16 = n ^ n12;
        n12 = n2 & n3 | n12 & n;                   // carry
        n14 = (n16 ^ n2) << n4 ^ n14;
    } while (n10 != -11520);
}
```

### 2. Virtual machine (`vm`)

Pure integer methods are compiled to bytecode for a stack VM. The method keeps its
signature and becomes one call into the interpreter.

- Every build generates its own interpreter, with shuffled opcode numbers and random names.
- Unrelated call-graph components get separate package-adjacent companion classes. Each
  companion builds its encrypted `byte[]` once and reuses it; application stubs no longer
  concatenate or decode the whole program on every call.
- VM value and call-frame arrays grow geometrically, so valid large frames and finite deep
  recursion are not capped at the old 8,192 values / 1,024 calls.
- The program is encrypted with a rolling key. Every opcode and operand is decrypted with
  the current key through an MBA expression. After each instruction, the key is updated
  from the opcode and the operand, so it depends on the path taken. Jumps and calls re-key
  to the target, and returns restore the caller's key.
- Decoy handlers, 2–3 times as many as real ones, look like real handlers. Some of them
  call real methods.
- Opaque predicates based on number-theory facts (`x(x+1)` is even, `x² mod 8 ∈ {0,1,4}`,
  `3 | x³−x`, `x² ≠ 7y²−1`) sit in real handlers and guard dead blocks in the VM program.

```java
public static int mix(int n, int n2) {
    return (int)Esapmx.Tin("\u000f\u0090\u00a3>\u0088\u00d7\u0080\u00ed3\u0097...",
            -52088282, new long[]{n, n2},
            0x64B91C383E9F86F4L ^ 2922683133594899112L * -2609114782056416859L);
}

// in the generated interpreter
case 88: {
    n6 = Esapmx.zz(Esapmx.kk(byArray, n3), (int)(l2 >>> 32));   // decrypt the operand
    n3 += 4;
    lArray2[n2++] = n6;
    if (!Esapmx.hc(lArray2[n2 - 1], l2)) n2 = (int)l2;          // opaque: x² mod 8 ∈ {0,1,4}
    l2 = Esapmx.na(l2, n7, n6, ...);                              // roll the key
    continue block69;
}
```

### 3. Constant scrambling (`scramble`)

A custom bit-level IR (`lockstitch.ir`) represents values as single bits. Every bit of
every integer constant becomes the XOR of bits from several pool variables, each rotated
by an amount that is itself computed from other pool variables. No single variable holds a
constant, and no mask or shift amount in the output reveals the bit layout. The large
reassembly graphs live in private synthetic helpers, while callers retain shared pool and
cache state; later key threading still protects those helpers.

```java
int n = 552852466;
int n2 = -843038345;
...
int n21 = n2 ^ (n20 << n16 + -582292984 | n20 >>> -(n15 + -2006663064));
int n22 = n13;
int n23 = n21 ^= n22 << (n14 ^ n15) | n22 >>> -(n14 ^ n15);
int x = a * (n23 << n18 - n17 | n23 >>> -(n18 - n17)) + b;      // 31
...
return (x >> (n40 << (n14 ^ n15) | n40 >>> -(n16 ^ n14))) - (b & (n47 << n18 - n16 | n47 >>> -(n18 + n15)));
```

### 4. Key threading and MBA (`keys`)

A 32-bit key is passed along every call between application methods. Each basic block has
its own key, and every legal jump adjusts the key on the way in. Exception handlers
derive their key from the region they protect.

Every constant, every call's outgoing key and the VM entry data are decoded from the live
key through randomly generated MBA identities. Arithmetic is rewritten into MBA too. The
key works as a control-flow guard: a jump, call or handler entry that the original program
never makes produces wrong values, not an error. Large decoders, key derivations and MBA
expressions are outlined into typed helpers, so size pressure no longer disables block keys
or causes later arithmetic sites to be skipped.

```java
public static int mix(int n, int n2) {
    return VmMath.$lockstitch$0(n, n2, 7);
}

public static int $lockstitch$0(int n, int n2, int n3) {
    int n4 = (n3 << 2) + -938007351;                                         // block key
    n4 = -59882163 * (0 - (0x68893BED ^ n4) + 2 * (n4 | 0x68893BED)) + 1469017325;
    int n5 = 86743783 * (-1 + n4 - 360612104) + -2076313028;
    int n7 = a * (-1028035413 * (0x34F92D5E ^ n5) + -1578794337);           // 31, from the key
    int x = n7 + ~(n7 & ~n7 & (n4 ^ n7)) - ~n6;                              // + b, as MBA
    n6 = x >>> (0x2FA555D9 ^ n5);                                            // 7, from the key
    ...
}
```

### All passes

With all four passes, the arithmetic runs as bit loops inside the encrypted VM. Constant
scrambling then scatters the VM's entry data, and key threading decodes those pieces from
the live key. Generated computations are deliberately split across helpers and companion
classes instead of being abandoned near a method-size limit; this can make heavily
protected output much larger. See `examples/RESULTS.md` for current measured sizes.

## Examples

[`examples/`](examples) has ten small programs: checksums, XTEA, hashes, a shuffle, modular
exponentiation, a sieve, a license-key checker, a tokenizer, recursion and an annotated
example. `examples/run.sh` protects each one with several seeds and pass subsets, runs it
under `-Xverify:all`, and compares the output with the original. Results, timings and sizes
are in [`examples/RESULTS.md`](examples/RESULTS.md).

## Limits

These are known limits, not design choices.

- **Class-file limits.** A JVM method still holds at most 64 KiB of bytecode, a descriptor
  at most 255 parameter slots, and a class at most 65,535 methods/constant-pool entries.
  Generated bit loops, constant reconstruction, key decoders and MBAs are now split into
  bounded helper methods; VM programs and their data are split into companion classes.
  One indivisible generated computation that cannot fit is skipped or rejected with a
  focused diagnostic rather than producing an invalid class. Arbitrary original CFGs are
  not split.
- **Cost.** With all passes, output grows substantially and math-heavy code runs much slower,
  up to seconds for work that took milliseconds. Use `@Exclude` or `--passes` on hot code.
- **Resources.** VM stacks grow as needed. As with ordinary JVM execution, extreme depth or
  allocation can still end in `StackOverflowError`/`OutOfMemoryError`; there is no fixed
  lockstitch call-depth ceiling.
- **Coverage.**
  - The VM takes only static methods on `int`/`long` values without exceptions, objects or
    division.
  - Bit loops skip division, remainder and conversions.
  - Signed and multi-release JARs are rejected with the unsupported entry named in the error.
- **ZIP metadata.** Entry methods, comments, extra fields and timestamps, plus the archive
  comment, are preserved. Resource and service-file bytes are unchanged. Generated entries
  use the ZIP epoch and sorted order. Java's ZIP API does not expose Unix external attributes,
  so those attributes are the one archive-metadata field lockstitch cannot preserve.

## Build

```sh
./gradlew test       # tests, run under -Xverify:all
./gradlew fatJar     # build/libs/lockstitch.jar
./examples/run.sh    # protect and check the examples
```

To release, raise `version` in `build.gradle`, push, and run **Actions → release → Run
workflow**. It tests, checks the examples, tags `v<version>`, and publishes the reproducible
JAR and distribution ZIP with a `SHA256SUMS` file. `./gradlew -q printVersion` prints the
version used by the workflow.

## License

MIT, see [LICENSE](LICENSE).
