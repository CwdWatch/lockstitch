package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.tree.*;

final class IntegralConstants {
    private IntegralConstants() {}

    /** Run once on the original instructions. The caller initializes the int key local. */
    static void encode(MethodNode method, int keySlot, int expectedKey) {
        int extraStack = 0;
        for (AbstractInsnNode original : method.instructions.toArray()) {
            int op = original.getOpcode();
            InsnList code = new InsnList();
            if (original instanceof IincInsnNode inc) {
                code.add(new VarInsnNode(ILOAD, inc.var));
                decode(code, inc.incr, false, keySlot, expectedKey);
                code.add(new InsnNode(IADD));
                code.add(new VarInsnNode(ISTORE, inc.var));
                extraStack = Math.max(extraStack, 4);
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
                decode(code, value, wide, keySlot, expectedKey);
                extraStack = Math.max(extraStack, wide ? 4 : 2);
            }
            method.instructions.insertBefore(original, code);
            method.instructions.remove(original);
        }
        method.maxStack = Math.min(65535, method.maxStack + extraStack);
    }

    private static void decode(InsnList code, long value, boolean wide, int slot, int key) {
        // a XOR b = (a + b) - 2 * (a & b), modulo the operand width.
        long bits = value ^ key;
        for (int op : new int[]{wide ? LADD : IADD, wide ? LAND : IAND}) {
            if (wide) code.add(new LdcInsnNode(bits));
            else code.add(new LdcInsnNode((int) bits));
            code.add(new VarInsnNode(ILOAD, slot));
            if (wide) code.add(new InsnNode(I2L));
            code.add(new InsnNode(op));
        }
        code.add(new InsnNode(wide ? DUP2 : DUP));
        code.add(new InsnNode(wide ? LADD : IADD));
        code.add(new InsnNode(wide ? LSUB : ISUB));
    }
}
