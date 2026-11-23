package lockstitch;

import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

final class KeyBody {
    private KeyBody() {}

    /**
     * Requires an original concrete body read with EXPAND_FRAMES. The extra argument,
     * if present, occupies the first slot after the original parameters, possibly
     * an original scratch local. Consume it before that local can be reused. When
     * the original body had no scratch locals, input and result use the same slot.
     */
    static void enter(MethodNode method, int inputSlot, int seed, int tagBits, int delta) {
        int slot = method.maxLocals;
        if (slot < 0 || slot >= 65535) {
            throw new IllegalArgumentException("No room for key local: maxLocals=" + slot);
        }
        if (inputSlot < -1 || inputSlot > slot || delta == 0) {
            throw new IllegalArgumentException("Invalid input slot or zero key delta");
        }

        for (var insn : method.instructions) {
            if (!(insn instanceof FrameNode frame)) continue;
            if (frame.type != Opcodes.F_NEW) {
                throw new IllegalArgumentException("Expected expanded stack map frames");
            }
            // The expanded list omits the implicit second slot of long/double.
            // An explicit TOP, including one following a wide value, is its own slot.
            List<Object> locals = frame.local == null ? new ArrayList<>() : new ArrayList<>(frame.local);
            int width = 0;
            for (Object local : locals) {
                width += Opcodes.LONG.equals(local) || Opcodes.DOUBLE.equals(local) ? 2 : 1;
            }
            if (width > slot) throw new IllegalArgumentException("Frame exceeds original maxLocals");
            while (width < slot) {
                locals.add(Opcodes.TOP);
                width++;
            }
            locals.add(Opcodes.INTEGER);
            frame.local = locals;
        }

        InsnList entry = new InsnList();
        entry.add(inputSlot == -1 ? new LdcInsnNode(seed) : new VarInsnNode(Opcodes.ILOAD, inputSlot));
        if (tagBits != 0) {
            entry.add(new LdcInsnNode(tagBits));
            entry.add(new InsnNode(Opcodes.ISHL));
        }
        entry.add(new LdcInsnNode(delta));
        entry.add(new InsnNode(Opcodes.IADD));
        entry.add(new VarInsnNode(Opcodes.ISTORE, slot));
        method.instructions.insert(entry); // Old back edges and handlers skip initialization.
        method.maxLocals = slot + 1;
        method.maxStack = Math.max(method.maxStack, 2);
    }

    /** Replace code without mutating any code lists already transferred to keyed. */
    static void bridge(MethodNode abi, String owner, boolean isInterface, MethodNode keyed, int seed) {
        boolean isStatic = (abi.access & Opcodes.ACC_STATIC) != 0;
        InsnList body = new InsnList();
        int slot = 0;
        if (!isStatic) body.add(new VarInsnNode(Opcodes.ALOAD, slot++));
        for (Type arg : Type.getArgumentTypes(abi.desc)) {
            body.add(new VarInsnNode(arg.getOpcode(Opcodes.ILOAD), slot));
            slot += arg.getSize();
        }
        body.add(new LdcInsnNode(seed));
        body.add(new MethodInsnNode(isStatic ? Opcodes.INVOKESTATIC : Opcodes.INVOKESPECIAL,
                owner, keyed.name, keyed.desc, isInterface));
        Type result = Type.getReturnType(abi.desc);
        body.add(new InsnNode(result.getOpcode(Opcodes.IRETURN)));

        abi.instructions = body;
        abi.tryCatchBlocks = new ArrayList<>();
        abi.localVariables = null;
        abi.visibleLocalVariableAnnotations = null;
        abi.invisibleLocalVariableAnnotations = null;
        abi.maxLocals = slot;
        abi.maxStack = Math.max(slot + 1, result.getSize());
    }
}
