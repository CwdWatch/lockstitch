package lockstitch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

/**
 * Fixtures for the lowering pass. Each method is the smallest body that pins one
 * dimension of the mapping. Expected streams are StackVm bytecode: opcode byte,
 * then one LEB128 operand, with PUSH/LOAD/STORE payloads zigzag-encoded.
 *
 * Decisions these fixtures encode, which the implementation must match:
 *  - unreachable/required operands are 0
 *  - LOAD/STORE address is stack[fp + n]; arguments arrive below fp
 *    (argument k of n maps to fp - (n - k)), so original local slots >= n
 *    map to fp + (slot - n) after ENTER reserves them
 *  - RET's operand is the argument count of the current method
 *  - branch and call targets are absolute byte offsets into the stream
 *  - ENTER and RET operands are counts and read unsigned; only PUSH/LOAD/STORE
 *    payloads are zigzag-encoded
 */
class LoweringTest {
    private static MethodNode method(String desc, int maxLocals, AbstractInsnNode... insns) {
        MethodNode m = new MethodNode(Opcodes.ACC_STATIC, "fixture", desc, null, null);
        m.maxLocals = maxLocals;
        for (AbstractInsnNode i : insns) m.instructions.add(i);
        return m;
    }

    private static InsnNode op(int opcode) {
        return new InsnNode(opcode);
    }

    private static VarInsnNode var(int opcode, int slot) {
        return new VarInsnNode(opcode, slot);
    }

    private static IntInsnNode push(int value) {
        return new IntInsnNode(Opcodes.BIPUSH, value);
    }

    private static final int PUSH = StackVm.PUSH, ADD = StackVm.ADD, RET = StackVm.RET;

    /** F1: straight-line arithmetic and return. */
    @Test
    void f1LowersArithmetic() {
        MethodNode m = method("()I", 0,
                op(Opcodes.ICONST_2), op(Opcodes.ICONST_3), op(Opcodes.IADD), op(Opcodes.IRETURN));
        byte[] expected = VmCode.assemble(PUSH, 2, PUSH, 3, ADD, RET, 0);
        assertArrayEquals(expected, Lowering.lower(m));
    }

    /** F2: two arguments, one local above the frame pointer. */
    @Test
    void f2LowersLocalsAndArguments() {
        MethodNode m = method("(II)I", 3,
                var(Opcodes.ILOAD, 0), var(Opcodes.ILOAD, 1), op(Opcodes.IADD),
                var(Opcodes.ISTORE, 2), var(Opcodes.ILOAD, 2), op(Opcodes.IRETURN));
        byte[] expected = VmCode.assemble(
                StackVm.ENTER, 1,  // fp+0 holds original slot 2
                StackVm.LOAD, -2,  // argument 0
                StackVm.LOAD, -1,  // argument 1
                ADD,
                StackVm.STORE, 0,
                StackVm.LOAD, 0,
                RET, 2);
        assertArrayEquals(expected, Lowering.lower(m));
    }

    /** F3: a forward branch, so targets must be absolute byte offsets. */
    @Test
    void f3LowersForwardBranch() {
        var label = new LabelNode();
        MethodNode m = method("()I", 0,
                op(Opcodes.ICONST_1), new JumpInsnNode(Opcodes.IFEQ, label),
                push(7), op(Opcodes.IRETURN),
                label, push(9), op(Opcodes.IRETURN));
        byte[] expected = VmCode.assemble(
                PUSH, 1, StackVm.JZ, "else", PUSH, 7, RET, 0,
                "else:", PUSH, 9, RET, 0);
        assertArrayEquals(expected, Lowering.lower(m));
    }

    /** Falling into a jump target goes through a JMP, so the target starts its own key chain. */
    @Test
    void f4FallThroughIntoATargetIsExplicit() {
        var top = new LabelNode();
        MethodNode m = method("(I)I", 1,
                top, var(Opcodes.ILOAD, 0), new JumpInsnNode(Opcodes.IFNE, top),
                op(Opcodes.ICONST_0), op(Opcodes.IRETURN));
        byte[] expected = VmCode.assemble(
                StackVm.JMP, "top", "top:", StackVm.LOAD, -1, StackVm.SEXT, 0, StackVm.JNZ, "top", PUSH, 0, RET, 1);
        assertArrayEquals(expected, Lowering.lower(m));
    }
}
