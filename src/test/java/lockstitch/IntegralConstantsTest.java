package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.lang.invoke.MethodHandles;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;

class IntegralConstantsTest {
    private static final int KEY = -3;

    private static Class<?> compile(MethodNode method) throws IllegalAccessException {
        IntegralConstants.encode(method, 0, KEY);
        ClassWriter writer = new ClassWriter(0);
        writer.visit(V17, ACC_PUBLIC, "lockstitch/LiteralExample", null, "java/lang/Object", null);
        method.accept(writer);
        writer.visitEnd();
        return MethodHandles.lookup().defineHiddenClass(writer.toByteArray(), true).lookupClass();
    }

    @Test
    void reconstructsWideLiteralWithSignExtendedKey() throws Exception {
        MethodNode method = new MethodNode(ACC_PUBLIC | ACC_STATIC, "value", "(I)J", null, null);
        method.visitLdcInsn(Long.MAX_VALUE);
        method.visitInsn(LRETURN);
        method.visitMaxs(2, 1);
        var value = compile(method).getMethod("value", int.class);
        assertEquals(Long.MAX_VALUE, value.invoke(null, KEY));
        assertEquals(Long.MAX_VALUE ^ KEY, value.invoke(null, 0));
    }

    @Test
    void rewritesIncrementButKeepsNewarrayType() throws Exception {
        MethodNode method = new MethodNode(ACC_PUBLIC | ACC_STATIC, "value", "(II)I", null, null);
        method.visitInsn(ICONST_0);
        method.visitIntInsn(NEWARRAY, T_SHORT);
        IntInsnNode array = (IntInsnNode) method.instructions.getLast();
        method.visitInsn(POP);
        method.visitIincInsn(1, -1);
        method.visitVarInsn(ILOAD, 1);
        method.visitInsn(IRETURN);
        method.visitMaxs(1, 2);
        var value = compile(method).getMethod("value", int.class, int.class);
        assertTrue(method.instructions.contains(array));
        assertEquals(T_SHORT, array.operand);
        for (var instruction : method.instructions) assertFalse(instruction instanceof IincInsnNode);
        assertEquals(Integer.MAX_VALUE, value.invoke(null, KEY, Integer.MIN_VALUE));
    }
}
