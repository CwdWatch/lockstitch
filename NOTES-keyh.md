# KeyThreading hardening (branch keyh)

## Changes
- Handlers: block keys are assigned so that every block a handler protects (any instruction inside one of its try
  ranges) shares a random bit field with a per-handler value, and every other block differs in that field.
  At handler entry: `key = key & mask`, then a fix-up maps the field value to the handler block key. A jump into
  a handler from an unprotected block gives a wrong key. The base-key local is gone. Handlers with equal
  protected sets share a field; at most 10 distinct fields (3+ bits each, up to 16); further handlers get an
  empty mask (check passes, the old weakness). A handler label that is a jump target or a fall-through
  target makes the method flat.
- Size: constant-only subtrees are folded (the old stored-literal polynomial was a constant expression);
  decoder levels CHEAP/MEDIUM/FULL (`IntegralConstants.Level`), depth cap 4; blocks inside a backward-jump span are
  hot and get CHEAP decoders, short edge fix-ups and 1-2 term MBA identities. A block with >= 3 constant/call sites
  computes one derived local from its key at its start (FULL decoder, or CHEAP in hot code); its sites decode from
  that with one xor/add/sub (optionally affine). Edge fix-ups are mostly one-instruction-group forms.
  FlowMix keyed class 34212 -> 12229 bytes, KeySteps 4120 -> 2025 (7.3.x seed 7, Probe before ConstantScramble).
- VM stubs (names in `lowered`) are keyed like any method: the entry offset, argument count, array indices
  are decoded from the live key (LDC literals at FULL level, never shared), the bridge keeps the original ABI.
  A wrong key gives a wrong stream entry. Lowering can add its seed constants to the stub and they are covered.

## Limits
- Derived-local sites are one xor/add/sub from a block-local value; a symbolic executor that knows the flow recovers all.
- Handler check is per bit field, so a jump from a protected block into the handler is allowed (same as a throw).
- Keyed stubs add many small constants; ConstantScramble (run after) multiplies each, so VmMath grows in the final jar.
