# Lockstitch

Lockstitch rewrites Java bytecode with ASM. Its first pass threads a 32-bit key
through application calls and uses the live key to reconstruct integer constants.

```sh
./gradlew test
./gradlew run --args="input.jar output.jar 12345"
```

Use `gradlew.bat` on Windows. The seed is a signed decimal `int`. The output must
be a new path. To use the pass without JAR I/O, call
`KeyThreading.transform(Map<String, byte[]> classes, int seed)` with JVM internal
names such as `example/Main`. Lockstitch targets Java 17.

### How the key travels

* The original method descriptor remains callable. Its entry supplies the seed to
  a synthetic implementation with one extra, trailing `int`. Direct calls inside
  the input use the caller's **live** body key plus a precomputed adjustment.
* Different caller methods get distinct incoming keys at a shared callee. The
  keys differ in high tag bits; the callee shifts those bits out and adds a
  method-specific delta. This gives it one known body key without enumerating
  paths or limiting recursion. There is no global or thread-local key state.
* Each original `int`/`long` literal push and `iinc` increment is encoded using
  the expected body key. Emitted bytecode decodes it with the actual local key
  using mixed boolean-arithmetic operations. Arithmetic wraps at the JVM operand
  width; for `long`, the `int` key is sign-extended. No solver is required.

### Boundaries

Static, private, final, and supported `invokespecial` calls can carry the key
when the target is in the input. Constructors use a keyed overload if its
signature is free. Class initializers, colliding constructors, and methods
already at the JVM parameter-slot limit start from the seed instead.
Open virtual/interface dispatch, method handles, `invokedynamic`, native methods,
and calls outside the input keep their original ABI. If such a call reaches a
transformed body through its original entry, it starts a new key chain.

This is constant encoding, **not** authentication or proof of a valid call path.
Caller tags intentionally normalize to the same body key. Floating-point values,
strings, switch labels, and field `ConstantValue` attributes are not encoded.
Synthetic members can change reflection results, stack traces, and implicit Java
serialization IDs. Use explicit `serialVersionUID` values for serialized types.
The JAR front end preserves resource contents and rejects signed JARs and
versioned classes. The pass rejects unrecognized class-file attributes on rewritten
classes rather than copying possibly invalid offsets or constant-pool indices.
