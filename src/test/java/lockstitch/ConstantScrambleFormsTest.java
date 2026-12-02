package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;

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

    private static byte[] manyConstantsFixture(int sites) {
        var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(V17, ACC_PUBLIC, "Many", null, "java/lang/Object", null);
        var collision = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "$scramble$0", "()V", null, null);
        collision.visitCode();
        collision.visitInsn(RETURN);
        collision.visitMaxs(0, 0);
        collision.visitEnd();
        var m = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "mix", "()I", null, null);
        m.visitCode();
        m.visitLdcInsn(0x13579BDF);
        for (int i = 1; i < sites; i++) {
            m.visitLdcInsn(0x13579BDF ^ i * 0x9E3779B9);
            m.visitInsn(IADD);
        }
        m.visitInsn(IRETURN);
        m.visitMaxs(0, 0);
        m.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    private static Class<?> define(byte[] b) {
        return define("T", b);
    }

    private static Class<?> define(String name, byte[] b) {
        var l = new ClassLoader(ConstantScrambleFormsTest.class.getClassLoader()) {
            Class<?> d() { return defineClass(name, b, 0, b.length); }
        };
        return l.d();
    }

    @Test
    void everyConstantKindKeepsItsValue() throws Exception {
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
        }
    }

    @Test
    void largeMethodsUseDeterministicCollisionSafeHelpersForEverySite() throws Exception {
        int sites = 128;
        byte[] plain = manyConstantsFixture(sites);
        byte[] first = ConstantScramble.transform(Map.of("Many", plain), 73).get("Many");
        byte[] same = ConstantScramble.transform(Map.of("Many", plain), 73).get("Many");
        byte[] other = ConstantScramble.transform(Map.of("Many", plain), 74).get("Many");
        assertArrayEquals(first, same);
        assertFalse(java.util.Arrays.equals(first, other));
        assertEquals(define("Many", plain).getMethod("mix").invoke(null),
                define("Many", first).getMethod("mix").invoke(null));

        var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(first).accept(node, org.objectweb.asm.ClassReader.EXPAND_FRAMES);
        var helpers = node.methods.stream()
                .filter(m -> (m.access & ACC_SYNTHETIC) != 0 && m.name.startsWith("$scramble$"))
                .toList();
        assertEquals(sites, helpers.size());
        assertEquals(sites, helpers.stream().map(m -> m.name).distinct().count());
        assertTrue(helpers.stream().noneMatch(m -> m.name.equals("$scramble$0")));
        assertTrue(helpers.stream().allMatch(m ->
                (m.access & (ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC))
                        == (ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC)));
        assertTrue(helpers.stream().mapToInt(m -> m.instructions.size()).sum() > 4000,
                "fixture must exceed the removed 4000-instruction fallback");
        var caller = node.methods.stream().filter(m -> m.name.equals("mix")).findFirst().orElseThrow();
        long calls = java.util.stream.StreamSupport.stream(caller.instructions.spliterator(), false)
                .filter(i -> i instanceof org.objectweb.asm.tree.MethodInsnNode call
                        && call.owner.equals("Many") && call.name.startsWith("$scramble$"))
                .count();
        assertEquals(sites, calls);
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
        assertTrue(after < before * 4, before + " -> " + after);
    }

    private static Map<String, byte[]> input(Class<?> type) throws Exception {
        return Map.of(Type.getInternalName(type), BehaviorSupport.bytes(type));
    }

    @Test
    void scrambleBeforeKeyThreadingKeepsBehaviorAndBindsToTheKey() throws Exception {
        for (Class<?> type : new Class<?>[]{lockstitch.fixtures.VmMath.class, lockstitch.fixtures.FlowMix.class}) {
            for (int seed : new int[]{1, 2, 3}) {
                var lowered = Lowering.transform(input(type));
                var serial = BitSerial.transform(lowered.classes(), seed);
                var scrambled = ConstantScramble.transform(serial, seed);
                var out = KeyThreading.transform(scrambled, seed, lowered.lowered(), true);
                BehaviorSupport.assertSameBehavior(type, BehaviorSupport.define(out, type));
            }
        }
        // A wrong entry key changes what keyed methods compute, now that pool literals are key-encoded.
        int seed = 4242, differing = 0;
        var type = lockstitch.fixtures.FlowMix.class;
        var keyed = BehaviorSupport.define(KeyThreading.transform(ConstantScramble.transform(input(type), seed), seed), type);
        for (var m : keyed.getDeclaredMethods()) {
            if (!m.isSynthetic() || !java.lang.reflect.Modifier.isStatic(m.getModifiers()) || m.getParameterCount() == 0) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p[p.length - 1] != int.class) continue;
            m.setAccessible(true);
            Object[] args = new Object[p.length];
            for (int i = 0; i < p.length; i++) args[i] = p[i] == long.class ? (Object) 77L : p[i] == int.class ? (Object) 5 : null;
            args[p.length - 1] = seed;
            Object good, bad;
            try { good = m.invoke(null, args); } catch (Exception e) { good = "throws"; }
            args[p.length - 1] = seed ^ 0x10;
            try { bad = m.invoke(null, args); } catch (Exception e) { bad = "throws"; }
            if (!java.util.Objects.equals(good, bad)) differing++;
        }
        assertTrue(differing >= 4, "differing " + differing);
    }
}
