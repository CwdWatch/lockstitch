package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.Random;
import java.util.function.Function;
import org.objectweb.asm.tree.*;

final class IntegralConstants {
    private IntegralConstants() {}

    /** Decoder cost: CHEAP for hot code, FULL for the constants that matter most. */
    enum Level { CHEAP, MEDIUM, FULL }

    /** An int local that holds {@code value} whenever the code reading it runs. */
    record Source(int slot, int value) {}

    private static final int MAX_DEPTH = 4;

    /** Single-key form, for a body whose key local holds {@code expectedKey} everywhere. */
    static void encode(MethodNode method, int keySlot, int expectedKey) {
        var source = new Source(keySlot, expectedKey);
        encode(method, insn -> source, insn -> Level.MEDIUM, new Random(expectedKey));
    }

    /** True for the instructions {@link #encode} replaces by a decoder. */
    static boolean isSite(AbstractInsnNode insn) {
        int op = insn.getOpcode();
        return insn instanceof IincInsnNode || (op >= ICONST_M1 && op <= ICONST_5) || op == BIPUSH || op == SIPUSH
                || op == LCONST_0 || op == LCONST_1
                || (insn instanceof LdcInsnNode ldc && (ldc.cst instanceof Integer || ldc.cst instanceof Long));
    }

    /** Run once on the original instructions. {@code source} tells which live local holds what at each one. */
    static void encode(MethodNode method, Function<AbstractInsnNode, Source> source,
            Function<AbstractInsnNode, Level> level, Random rng) {
        int extraStack = 0;
        for (AbstractInsnNode original : method.instructions.toArray()) {
            if (!isSite(original)) continue;
            int op = original.getOpcode();
            InsnList code = new InsnList();
            Source src = source.apply(original);
            Level lv = level.apply(original);
            if (original instanceof IincInsnNode inc) {
                code.add(new VarInsnNode(ILOAD, inc.var));
                extraStack = Math.max(extraStack, 1 + decode(code, inc.incr, false, src, rng, lv));
                code.add(new InsnNode(IADD));
                code.add(new VarInsnNode(ISTORE, inc.var));
            } else {
                long value;
                boolean wide = false;
                if (op >= ICONST_M1 && op <= ICONST_5) value = op - ICONST_0;
                else if (op == BIPUSH || op == SIPUSH) value = ((IntInsnNode) original).operand;
                else if (op == LCONST_0 || op == LCONST_1) {
                    value = op - LCONST_0;
                    wide = true;
                } else if (((LdcInsnNode) original).cst instanceof Integer i) value = i;
                else {
                    value = (Long) ((LdcInsnNode) original).cst;
                    wide = true;
                }
                extraStack = Math.max(extraStack, decode(code, value, wide, src, rng, lv));
            }
            method.instructions.insertBefore(original, code);
            method.instructions.remove(original);
        }
        method.maxStack = Math.min(65535, method.maxStack + extraStack);
    }

    /**
     * Pushes {@code value} given that the source local holds its value. Any other value there yields a
     * different result. Returns the stack slots used.
     */
    static int decode(InsnList code, long value, boolean wide, Source src, Random rng, Level level) {
        Mba.Expr e = decoder(value, src.value(), rng, level);
        e.emit(code, wide, (out, index, w) -> {
            out.add(new VarInsnNode(ILOAD, src.slot()));
            if (w) out.add(new InsnNode(I2L));
        });
        return (wide ? 2 : 1) * (e.depth() + 1);
    }

    /**
     * Builds an expression equal to {@code value} (modulo 2^32, or 2^64 when the key is sign extended)
     * when Var(0) = key. The stored literal is the preimage that makes the result come out. CHEAP is one
     * xor, add or sub with the key, optionally under an affine map. The other levels use a random MBA
     * of the key under an invertible map; every constant-only subtree is folded, so no MBA works on a
     * constant.
     */
    static Mba.Expr decoder(long value, int key, Random rng, Level level) {
        long k = key;
        Mba.Kind kind = new Mba.Kind[]{Mba.Kind.XOR, Mba.Kind.ADD, Mba.Kind.SUB}[rng.nextInt(3)];
        boolean keyFirst = kind == Mba.Kind.SUB && rng.nextBoolean();
        Mba.Perm outer = level == Level.FULL ? Mba.Perm.random(rng, rng.nextBoolean())
                : level == Level.MEDIUM || rng.nextBoolean() ? Mba.Perm.random(rng, false) : new Mba.Perm(0, 1, 0);
        long core = outer.inverse(value);
        long literal = switch (kind) {
            case XOR -> core ^ k;
            case ADD -> core - k;
            default -> keyFirst ? k - core : core + k;
        };
        Mba.Expr stored = new Mba.Const(literal);
        Mba.Expr body = null;
        for (int attempt = 0; attempt < 8 && (body == null || body.depth() > MAX_DEPTH); attempt++) {
            Mba.Expr third = new Mba.Const(rng.nextLong());
            Mba.Expr[] vars = keyFirst ? new Mba.Expr[]{new Mba.Var(0), stored, third}
                    : new Mba.Expr[]{stored, new Mba.Var(0), third};
            Mba.Expr identity = level == Level.CHEAP ? new Mba.Bin(kind == Mba.Kind.XOR ? '^' : kind == Mba.Kind.ADD ? '+' : '-',
                    new Mba.Var(0), new Mba.Var(1))
                    : Mba.linear(kind, 3, rng, level == Level.FULL ? 3 : 2, level == Level.FULL ? 6 : 4);
            body = Mba.fold(identity.subst(vars));
        }
        return Mba.fold(outer.apply(body));
    }
}
