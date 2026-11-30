package lockstitch;

import java.util.ArrayList;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

final class KeyBody {
    private KeyBody() {}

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
