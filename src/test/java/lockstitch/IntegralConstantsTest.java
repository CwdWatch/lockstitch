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
        var owner = new ClassNode();
        owner.visit(V17, ACC_PUBLIC, "lockstitch/LiteralExample", null, "java/lang/Object", null);
        owner.methods.add(method);
        IntegralConstants.encode(owner, method, 0, KEY);
        ClassWriter writer = new ClassWriter(0);
        owner.accept(writer);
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
        assertNotEquals(Long.MAX_VALUE, value.invoke(null, 0));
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

    @Test
    void mediumDecodersArePrivateStaticSyntheticHelpers() throws Exception {
        MethodNode method = new MethodNode(ACC_PUBLIC | ACC_STATIC, "value", "(I)I", null, null);
        method.visitLdcInsn(0x12345678);
        method.visitInsn(IRETURN);
        method.visitMaxs(1, 1);
        Class<?> type = compile(method);
        var helper = java.util.Arrays.stream(type.getDeclaredMethods())
                .filter(m -> m.getName().startsWith("$lockstitch$decode$")).findFirst().orElseThrow();
        assertTrue(helper.isSynthetic());
        assertTrue(java.lang.reflect.Modifier.isPrivate(helper.getModifiers()));
        assertTrue(java.lang.reflect.Modifier.isStatic(helper.getModifiers()));
        assertEquals(int.class, helper.getReturnType());
        assertArrayEquals(new Class<?>[]{int.class}, helper.getParameterTypes());
    }

    @Test
    void methodTableLimitHasAFocusedDiagnostic() {
        var owner = new ClassNode();
        owner.name = "lockstitch/FullMethodTable";
        var placeholder = new MethodNode();
        owner.methods.addAll(java.util.Collections.nCopies(65535, placeholder));
        var outliner = new IntegralConstants.Outliner(owner);
        var error = assertThrows(IllegalArgumentException.class,
                () -> outliner.decoder(1, false, 2, new java.util.Random(3), IntegralConstants.Level.MEDIUM));
        assertTrue(error.getMessage().contains("method table already has 65535 entries"));
        assertTrue(error.getMessage().contains("JVM limit 65535"));
    }

}
