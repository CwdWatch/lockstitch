# BitSerial (branch bith)

Changes
- Variable shift counts (ISHL/ISHR/IUSHR/LSHL/LSHR/LUSHR) become a shift stage: one loop over result bits, source
  position = pos +- (count & (bits-1)); left shifts read zero below bit 0, SHR clamps to the sign bit, USHR reads zero past the top.
  The count may be a plain push, an external stack value, or (int chains) any chain subtree (materialized first).
  In long chains the count is an int local. Constant left shifts stay inline.
- IINC is expanded to ILOAD/const/IADD/ISTORE first, so increments are serialized too.
- No seeded subset: the longest chain is converted everywhere. If it exceeds the budget, shorter chains are tried, then the
  scan moves on (partial conversion). Budgets: METHOD_BUDGET=3000, CLASS_BUDGET=9000 added insns
  (`transform(classes, seed, methodBudget, classBudget)` overrides). Locals are reused across chains of a method.
- Objects from NEW on the stack no longer block conversion (a label is inserted before NEW to name it in frames).
  UNINITIALIZED_THIS still blocks.
- Seed variation left: loop shape (top/bottom test), counter origin, bit order/permutation, bit extraction form, deposit op.
- Loops use only int/long locals, shifts, masks, IF_ICMPEQ/NE, GOTO, I2L/L2I: Lowering accepts the output.

Limits
- IDIV/IREM/LDIV/LREM, conversions (I2B etc.), compares, float ops are not serialized.
- Operands from calls/arrays are spilled to locals, not serialized themselves.
- Budget exhaustion leaves later ops in plain form. VmMath (bit>lower>key>scramble): class bytes 94953; key/scramble dominate.
