package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.MethodNode;

class ConstantScrambleFormsTest {
    private static final long[] LONGS = {0, 1, -1, 7, 255, 40000, 1L << 40, Long.MIN_VALUE, Long.MAX_VALUE, 0x123456789ABCDEFL};
    private static final int[] INTS = {-1, 0, 1, 5, 6, 100, 200, 40000, Integer.MIN_VALUE, Integer.MAX_VALUE, 0x12345678};

    /** Class T: ints() sums int constants (twice, to hit the cache), longs() sums long constants, branchy(x) has a frame. */
    private static byte[] fixture() {
        var cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        cw.visit(V17, ACC_PUBLIC, "T", null, "java/lang/Object", null);
        var m = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "ints", "()I", null, null);
        m.visitCode();
        m.visitInsn(ICONST_0);
        for (int pass = 0; pass < 2; pass++) {
            for (int v : INTS) {
                m.visitLdcInsn(v);
                m.visitInsn(IXOR);
                m.visitLdcInsn(31);
                m.visitInsn(IMUL);
            }
        }
        m.visitInsn(IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        m = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "longs", "()J", null, null);
        m.visitCode();
        m.visitInsn(LCONST_0);
        for (int pass = 0; pass < 2; pass++) {
            for (long v : LONGS) {
                m.visitLdcInsn(v);
                m.visitInsn(LXOR);
                m.visitLdcInsn(31L);
                m.visitInsn(LMUL);
            }
        }
        m.visitInsn(LRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        m = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "branchy", "(I)J", null, null);
        m.visitCode();
        var other = new org.objectweb.asm.Label();
        m.visitVarInsn(ILOAD, 0);
        m.visitJumpInsn(IFEQ, other);
        m.visitLdcInsn(123456789012L);
        m.visitInsn(LRETURN);
        m.visitLabel(other);
        m.visitLdcInsn(-987654321098L);
        m.visitIntInsn(BIPUSH, 9);
        m.visitInsn(I2L);
        m.visitInsn(LADD);
        m.visitInsn(LRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static Class<?> define(byte[] b) {
        var l = new ClassLoader(ConstantScrambleFormsTest.class.getClassLoader()) {
            Class<?> d() { return defineClass("T", b, 0, b.length); }
        };
        return l.d();
    }

    @Test
    void everyConstantKindKeepsItsValueAndNoLayoutConstantsAppear() throws Exception {
        byte[] plain = fixture();
        Class<?> p = define(plain);
        for (int seed = 0; seed < 20; seed++) {
            byte[] out = ConstantScramble.transform(Map.of("T", plain), seed).get("T");
            Class<?> c = define(out); // verified: -Xverify:all
            assertEquals(p.getMethod("ints").invoke(null), c.getMethod("ints").invoke(null));
            assertEquals(p.getMethod("longs").invoke(null), c.getMethod("longs").invoke(null));
            for (int x : new int[]{0, 1}) {
                assertEquals(p.getMethod("branchy", int.class).invoke(null, x), c.getMethod("branchy", int.class).invoke(null, x));
            }
            var node = new ClassNode();
            new ClassReader(out).accept(node, 0);
            for (MethodNode m : node.methods) {
                for (var insn : m.instructions) {
                    // Rotation counts and masks live in cells, so no 31/32/63/64-style layout constants are pushed.
                    if (insn instanceof IntInsnNode i && i.getOpcode() == BIPUSH) fail("BIPUSH " + i.operand + " in " + m.name + " seed " + seed);
                }
            }
        }
    }

    @Test
    void growthStaysSmall() throws Exception {
        var in = new LinkedHashMap<String, byte[]>();
        long before = 0, after = 0;
        for (Class<?> k : new Class<?>[]{StackVm.class, Lowering.class, KeyMethod.class, KeyThreading.class}) {
            try (var s = k.getResourceAsStream("/" + Type.getInternalName(k) + ".class")) {
                in.put(Type.getInternalName(k), s.readAllBytes());
            }
        }
        for (var e : ConstantScramble.transform(in, 3).entrySet()) {
            before += in.get(e.getKey()).length;
            after += e.getValue().length;
        }
        assertTrue(after < before * 2.5, before + " -> " + after);
    }
}
