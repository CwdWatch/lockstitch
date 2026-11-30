package lockstitch.ir;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;

class LiftLowerTest {
    private static final int[] INTS = {0, 1, -1, 5, 31, 32, 33, 63, 64, 255, -129, 40000,
            Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678, -0x7654321};
    private static final long[] LONGS = {0, 1, -1, 1L << 31, 1L << 32, -(1L << 32) - 5,
            Long.MAX_VALUE, Long.MIN_VALUE, 0x0123456789ABCDEFL};
    private static final int INT_LOCAL = 4, LONG_LOCAL = 5, FIRST_TEMP = 7;

    private static void push(List<AbstractInsnNode> p, boolean wide, Random r) {
        if (wide) p.add(new LdcInsnNode(r.nextBoolean() ? LONGS[r.nextInt(LONGS.length)] : r.nextLong()));
        else p.add(new LdcInsnNode(r.nextInt(3) == 0 ? r.nextInt() : INTS[r.nextInt(INTS.length)]));
    }

    /** A random straight-line program over a, b (int), c (long) and two scratch locals. */
    private static List<AbstractInsnNode> program(Random r) {
        List<AbstractInsnNode> p = new ArrayList<>();
        List<Boolean> stack = new ArrayList<>(); // true = long
        int[] ints = {IADD, ISUB, IAND, IOR, IXOR, ISHL, ISHR, IUSHR, IMUL};
        int[] longs = {LADD, LSUB, LAND, LOR, LXOR, LMUL};
        int[] longShifts = {LSHL, LSHR, LUSHR};
        int[] unary = {INEG, I2B, I2S, I2C};
        for (int i = 0, n = 4 + r.nextInt(12); i < n; i++) {
            int top = stack.size();
            boolean topWide = top > 0 && stack.get(top - 1);
            boolean twoInts = top > 1 && !topWide && !stack.get(top - 2);
            boolean twoLongs = top > 1 && topWide && stack.get(top - 2);
            switch (r.nextInt(9)) {
                case 0 -> { push(p, false, r); stack.add(false); }
                case 1 -> { push(p, true, r); stack.add(true); }
                case 2 -> { p.add(new VarInsnNode(ILOAD, r.nextInt(3) == 0 ? INT_LOCAL : r.nextInt(2))); stack.add(false); }
                case 3 -> { p.add(new VarInsnNode(LLOAD, r.nextInt(3) == 0 ? LONG_LOCAL : 2)); stack.add(true); }
                case 4 -> {
                    if (twoInts) { int op = ints[r.nextInt(ints.length)]; p.add(new InsnNode(op)); stack.remove(top - 1); }
                    else if (twoLongs) { p.add(new InsnNode(longs[r.nextInt(longs.length)])); stack.remove(top - 1); }
                    else if (top > 1 && !topWide && stack.get(top - 2)) {
                        p.add(new InsnNode(longShifts[r.nextInt(3)])); stack.remove(top - 1);
                    }
                }
                case 5 -> {
                    if (top > 0 && !topWide) p.add(new InsnNode(unary[r.nextInt(unary.length)]));
                    else if (top > 0) p.add(new InsnNode(LNEG));
                }
                case 6 -> {
                    if (top > 0 && !topWide) { p.add(new InsnNode(I2L)); stack.set(top - 1, true); }
                    else if (top > 0) { p.add(new InsnNode(L2I)); stack.set(top - 1, false); }
                }
                case 7 -> {
                    if (top > 0) { p.add(new InsnNode(topWide ? DUP2 : DUP)); stack.add(topWide); }
                }
                default -> {
                    if (top > 0) {
                        p.add(new VarInsnNode(topWide ? LSTORE : ISTORE, topWide ? LONG_LOCAL : INT_LOCAL));
                        stack.remove(top - 1);
                    }
                }
            }
        }
        if (stack.isEmpty()) { push(p, true, r); stack.add(true); }
        while (stack.size() > 1 || !stack.get(0)) {
            int top = stack.size();
            if (!stack.get(top - 1)) { p.add(new InsnNode(I2L)); stack.set(top - 1, true); }
            else if (top > 1) {
                if (!stack.get(top - 2)) {
                    // swap a long above an int: widen the int below via store/load
                    p.add(new VarInsnNode(LSTORE, FIRST_TEMP + 4));
                    p.add(new InsnNode(I2L));
                    p.add(new VarInsnNode(LLOAD, FIRST_TEMP + 4));
                    stack.set(top - 2, true);
                }
                p.add(new InsnNode(LXOR));
                stack.remove(top - 1);
            }
        }
        return p;
    }

    private static byte[] build(List<AbstractInsnNode> body) {
        var m = new MethodNode(ACC_PUBLIC | ACC_STATIC, "f", "(IIJ)J", null, null);
        m.instructions.add(new InsnNode(ICONST_0));
        m.instructions.add(new VarInsnNode(ISTORE, INT_LOCAL));
        m.instructions.add(new InsnNode(LCONST_0));
        m.instructions.add(new VarInsnNode(LSTORE, LONG_LOCAL));
        for (var i : body) m.instructions.add(i);
        m.instructions.add(new VarInsnNode(ILOAD, INT_LOCAL));
        m.instructions.add(new InsnNode(I2L));
        m.instructions.add(new InsnNode(LADD));
        m.instructions.add(new VarInsnNode(LLOAD, LONG_LOCAL));
        m.instructions.add(new InsnNode(LXOR));
        m.instructions.add(new InsnNode(LRETURN));
        var cn = new ClassNode();
        cn.version = V17;
        cn.access = ACC_PUBLIC;
        cn.name = "T";
        cn.superName = "java/lang/Object";
        cn.methods.add(m);
        var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cn.accept(cw);
        return cw.toByteArray();
    }

    private static java.lang.reflect.Method load(byte[] bytes) throws Exception {
        var loader = new ClassLoader(LiftLowerTest.class.getClassLoader()) {
            Class<?> define() { return defineClass("T", bytes, 0, bytes.length); }
        };
        return loader.define().getMethod("f", int.class, int.class, long.class);
    }

    private static AbstractInsnNode copy(AbstractInsnNode n) { return n.clone(new java.util.HashMap<>()); }

    @Test
    void liftAndLowerPreserveBehavior() throws Exception {
        int checked = 0;
        for (int seed = 0; seed < 400; seed++) {
            var r = new Random(seed);
            List<AbstractInsnNode> body = program(r);
            Lift.Result lifted;
            try {
                lifted = Lift.lift(body, new Random(seed), 3000);
            } catch (Lift.Unsupported e) {
                continue;
            }
            var code = Lower.emit(lifted, FIRST_TEMP + 5);
            List<AbstractInsnNode> lowered = new ArrayList<>();
            for (var i : code.insns()) lowered.add(i);
            var expected = load(build(body));
            var actual = load(build(lowered));
            for (int a : INTS) {
                for (int b : new int[]{a, 7, INTS[(a & 15)]}) {
                    for (long c : LONGS) {
                        assertEquals(expected.invoke(null, a, b, c), actual.invoke(null, a, b, c), "seed " + seed);
                    }
                }
            }
            checked++;
        }
        assertTrue(checked > 300, "checked " + checked);
    }

    @Test
    void graphSimplifiesAndSharesNodes() {
        var g = new Graph(null);
        int x = g.input(0), y = g.input(1);
        assertEquals(g.and(x, y), g.and(y, x));
        assertEquals(Graph.FALSE, g.and(x, g.not(x)));
        assertEquals(Graph.TRUE, g.xor(x, g.not(x)));
        assertEquals(x, g.not(g.not(x)));
        int[] sum = Bits.add(g, Bits.constant(40, 32), Bits.constant(2, 32));
        assertArrayEquals(Bits.constant(42, 32), sum);
    }
}
