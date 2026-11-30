package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.Random;
import java.util.function.ToIntFunction;
import org.objectweb.asm.tree.*;

final class IntegralConstants {
    private IntegralConstants() {}

    /** Decoder for one constant: Var(0) is the key local, Var(1) a second live int (or ignored). */
    record Decoder(Mba.Expr expr, boolean usesNoise) {}

    /** Single-key form, for a body whose key local holds {@code expectedKey} everywhere. */
    static void encode(MethodNode method, int keySlot, int expectedKey) {
        encode(method, keySlot, insn -> expectedKey, -1, new Random(expectedKey), false);
    }

    /**
     * Run once on the original instructions. The caller initializes the int key local, which holds
     * {@code keyAt(insn)} whenever that instruction runs. {@code noiseSlot} may name another int local.
     */
    static void encode(MethodNode method, int keySlot, ToIntFunction<AbstractInsnNode> keyAt, int noiseSlot,
            Random rng, boolean light) {
        int extraStack = 0;
        for (AbstractInsnNode original : method.instructions.toArray()) {
            int op = original.getOpcode();
            InsnList code = new InsnList();
            if (original instanceof IincInsnNode inc) {
                code.add(new VarInsnNode(ILOAD, inc.var));
                extraStack = Math.max(extraStack, 1 + decode(code, inc.incr, false, keySlot, keyAt.applyAsInt(original), noiseSlot, rng, light));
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
                } else if (original instanceof LdcInsnNode ldc && ldc.cst instanceof Integer i) value = i;
                else if (original instanceof LdcInsnNode ldc && ldc.cst instanceof Long l) {
                    value = l;
                    wide = true;
                } else continue;
                extraStack = Math.max(extraStack, decode(code, value, wide, keySlot, keyAt.applyAsInt(original), noiseSlot, rng, light));
            }
            method.instructions.insertBefore(original, code);
            method.instructions.remove(original);
        }
        method.maxStack = Math.min(65535, method.maxStack + extraStack);
    }

    /**
     * Pushes {@code value} given that the key local holds {@code key}. Any other key yields a different
     * value. Returns the stack slots used.
     */
    static int decode(InsnList code, long value, boolean wide, int keySlot, int key, int noiseSlot, Random rng,
            boolean light) {
        Decoder d = decoder(value, key, noiseSlot >= 0 && rng.nextBoolean(), rng, light);
        d.expr().emit(code, wide, (out, index, w) -> {
            out.add(new VarInsnNode(ILOAD, index == 0 ? keySlot : noiseSlot));
            if (w) out.add(new InsnNode(I2L));
        });
        return (wide ? 2 : 1) * (d.expr().depth() + 1);
    }

    /**
     * Builds an expression equal to {@code value} (modulo 2^32, or 2^64 when the key is sign extended)
     * when Var(0) = key. It is a random MBA of the key and a stored literal, wrapped in invertible
     * affine and quadratic maps; the stored literal is the preimage that makes the result come out.
     */
    static Decoder decoder(long value, int key, boolean noise, Random rng, boolean light) {
        long k = key;
        Mba.Kind kind = new Mba.Kind[]{Mba.Kind.XOR, Mba.Kind.ADD, Mba.Kind.SUB}[rng.nextInt(3)];
        boolean keyFirst = kind == Mba.Kind.SUB && rng.nextBoolean();

        Mba.Perm outer = light ? new Mba.Perm(0, 1, 0) : Mba.Perm.random(rng, false);
        Mba.Perm inner = light ? new Mba.Perm(0, 1, 0) : Mba.Perm.random(rng, rng.nextBoolean());
        long core = outer.inverse(value); // outer(core) == value
        long literal = switch (kind) {
            case XOR -> core ^ k;
            case ADD -> core - k;
            default -> keyFirst ? k - core : core + k;
        };
        Mba.Expr stored = light ? new Mba.Const(literal) : inner.apply(new Mba.Const(inner.inverse(literal)));
        Mba.Expr third = noise ? new Mba.Var(1) : new Mba.Const(rng.nextLong());
        Mba.Expr[] vars = keyFirst ? new Mba.Expr[]{new Mba.Var(0), stored, third}
                : new Mba.Expr[]{stored, new Mba.Var(0), third};
        Mba.Expr body = Mba.linear(kind, 3, rng, light ? 2 : 3, light ? 3 : 6).subst(vars);
        return new Decoder(light ? body : outer.apply(body), noise);
    }
}
