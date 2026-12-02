package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import lockstitch.fixtures.BitMath;
import lockstitch.fixtures.BitVar;
import lockstitch.fixtures.BitWide;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

class BitSerialTest {
    private static final int[] INTS = {0, 1, -1, 2, 7, 13, 255, -128, 40000,
            Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678, -0x7654321};
    private static final long[] LONGS = {0, 1, -1, 5, Long.MAX_VALUE, Long.MIN_VALUE, 0x123456789ABCDEFL,
            -0x7654321FEDCBAL, Integer.MIN_VALUE, 1L << 32};
    private static final List<Class<?>> FIXTURES = List.of(BitMath.class, VmMath.class, BitWide.class, BitVar.class);

    private static String name(Class<?> c) {
        return Type.getInternalName(c);
    }

    private static byte[] bytes(Class<?> c) throws Exception {
        try (var in = c.getResourceAsStream(c.getSimpleName() + ".class")) {
            return in.readAllBytes();
        }
    }

    private static Map<String, byte[]> originals() throws Exception {
        return originals(FIXTURES);
    }

    private static Map<String, byte[]> originals(List<Class<?>> fixtures) throws Exception {
        var map = new LinkedHashMap<String, byte[]>();
        for (var c : fixtures) map.put(name(c), bytes(c));
        return map;
    }

    /** Defines the fixtures in a fresh loader; the verifier runs on them (-Xverify:all). */
    private static Map<String, Class<?>> load(Map<String, byte[]> classes) throws Exception {
        var loader = new ClassLoader(BitSerialTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String n, boolean resolve) throws ClassNotFoundException {
                var bytes = classes.get(n.replace('.', '/'));
                if (bytes == null) return super.loadClass(n, resolve);
                Class<?> c = findLoadedClass(n);
                return c != null ? c : defineClass(n, bytes, 0, bytes.length);
            }
        };
        var result = new LinkedHashMap<String, Class<?>>();
        for (var n : classes.keySet()) result.put(n, Class.forName(n.replace('/', '.'), true, loader));
        return result;
    }

    private static Object[] argsFor(Class<?>[] types, int i) {
        var args = new Object[types.length];
        for (int k = 0; k < types.length; k++) {
            int pick = Math.floorMod(i * 31 + k * 17, 1 << 20);
            if (types[k] == int.class) args[k] = INTS[pick % INTS.length];
            else if (types[k] == long.class) args[k] = LONGS[pick % LONGS.length];
            else if (types[k] == int[].class) args[k] = new int[]{INTS[pick % INTS.length], pick % 40 - 5, pick % 70, -pick % 35};
            else if (types[k] == long[].class) args[k] = new long[]{LONGS[pick % LONGS.length], LONGS[(pick / 3) % LONGS.length]};
            else args[k] = "s" + pick % 5;
        }
        return args;
    }

    private static Object call(Method m, Object[] args) throws Exception {
        try {
            return m.invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            return e.getCause().getClass(); // exceptions must match too
        }
    }

    private static void assertSameBehavior(Map<String, Class<?>> transformed) throws Exception {
        for (var c : FIXTURES) {
            if (!transformed.containsKey(name(c))) continue;
            var copy = transformed.get(name(c));
            for (Method m : c.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                Method t = copy.getDeclaredMethod(m.getName(), m.getParameterTypes());
                boolean small = m.getName().equals("fact") || m.getName().equals("sumSquares") || m.getName().equals("loop");
                for (int i = 0; i < 400; i++) {
                    var args = argsFor(m.getParameterTypes(), i);
                    if (small) args[0] = ((Integer) args[0]) & 15;
                    assertEquals(call(m, args), call(t, args), m.getName() + java.util.Arrays.deepToString(args));
                }
            }
        }
        if (!transformed.containsKey(name(BitMath.class))) return;
        var ctor = transformed.get(name(BitMath.class)).getConstructor(int.class, int.class);
        for (int a : INTS) {
            for (int b : INTS) assertEquals(new BitMath(a, b).base(), baseOf(ctor, a, b));
        }
    }

    private static int baseOf(java.lang.reflect.Constructor<?> ctor, int a, int b) throws Exception {
        Object o = ctor.newInstance(a, b);
        return (int) o.getClass().getMethod("base").invoke(o);
    }

    private static int count(Map<String, byte[]> classes, String owner, int... opcodes) {
        var node = new ClassNode();
        new ClassReader(classes.get(owner)).accept(node, 0);
        var wanted = new HashSet<Integer>();
        for (int o : opcodes) wanted.add(o);
        int n = 0;
        for (var m : node.methods) for (var in : m.instructions) if (wanted.contains(in.getOpcode())) n++;
        return n;
    }

    private static byte[] generatedBudgetClass(String owner, int negations) {
        var node = new ClassNode();
        node.version = Opcodes.V17;
        node.access = Opcodes.ACC_PUBLIC | Opcodes.ACC_FINAL;
        node.name = owner;
        node.superName = "java/lang/Object";

        var collision = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC,
                "$lockstitch$bits$0", "()I", null, null);
        collision.instructions.add(new InsnNode(Opcodes.ICONST_0));
        collision.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(collision);

        var heavy = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "heavy", "(I)I", null, null);
        heavy.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
        for (int i = 0; i < negations; i++) heavy.instructions.add(new InsnNode(Opcodes.INEG));
        heavy.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(heavy);

        var later = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "later", "(II)I", null, null);
        later.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
        later.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
        later.instructions.add(new InsnNode(Opcodes.IMUL));
        later.instructions.add(new VarInsnNode(Opcodes.ILOAD, 0));
        later.instructions.add(new VarInsnNode(Opcodes.ILOAD, 1));
        later.instructions.add(new InsnNode(Opcodes.ISHL));
        later.instructions.add(new InsnNode(Opcodes.IXOR));
        later.instructions.add(new InsnNode(Opcodes.IRETURN));
        node.methods.add(later);

        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static List<MethodNode> bitHelpers(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
        return node.methods.stream().filter(m -> m.name.startsWith("$lockstitch$bits$")
                && (m.access & Opcodes.ACC_SYNTHETIC) != 0).toList();
    }

    private static MethodNode method(byte[] bytes, String name) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
        return node.methods.stream().filter(m -> m.name.equals(name)).findFirst().orElseThrow();
    }

    private static List<MethodNode> calledBitHelpers(byte[] bytes, String callerName) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
        var caller = node.methods.stream().filter(m -> m.name.equals(callerName)).findFirst().orElseThrow();
        var called = new HashSet<String>();
        for (var in : caller.instructions) {
            if (in instanceof MethodInsnNode call && call.name.startsWith("$lockstitch$bits$")) {
                called.add(call.name + call.desc);
            }
        }
        return node.methods.stream().filter(m -> called.contains(m.name + m.desc)).toList();
    }

    private static int loops(MethodNode method) {
        int loops = 0;
        for (var in : method.instructions) {
            if (in.getOpcode() == Opcodes.GOTO || in.getOpcode() == Opcodes.IF_ICMPNE) loops++;
        }
        return loops;
    }

    @Test
    void transformedClassesMatchOriginalsAcrossSeeds() throws Exception {
        for (int seed = 0; seed < 12; seed++) {
            assertSameBehavior(load(BitSerial.transform(originals(), seed)));
        }
    }

    @Test
    void outputIsDeterministicAndVariesWithSeed() throws Exception {
        var a = BitSerial.transform(originals(), 1);
        var b = BitSerial.transform(originals(), 1);
        var c = BitSerial.transform(originals(), 2);
        String key = name(BitMath.class);
        assertArrayEquals(a.get(key), b.get(key));
        assertFalse(java.util.Arrays.equals(a.get(key), c.get(key)));
    }

    @Test
    void chainsShareOneLoop() throws Exception {
        // chain(a,b,c,d): four leaves, three operations in one closed helper loop.
        for (int seed = 0; seed < 16; seed++) {
            byte[] output = BitSerial.transform(originals(), seed).get(name(BitMath.class));
            var helpers = calledBitHelpers(output, "chain");
            assertEquals(1, helpers.size());
            assertEquals(1, loops(helpers.get(0)));
        }
    }

    private static final Map<String, UnaryOperator<Map<String, byte[]>>> PASSES = Map.of(
            "bit", m -> BitSerial.transform(m, 5),
            "key", m -> KeyThreading.transform(m, 9),
            "lower", m -> Lowering.transform(m).classes());

    @Test
    void composesWithLoweringAndKeyThreadingInAnyOrder() throws Exception {
        var orders = List.of(
                List.of("bit", "lower"), List.of("lower", "bit"),
                List.of("bit", "key"), List.of("key", "bit"),
                List.of("lower", "key", "bit"), List.of("bit", "lower", "key"),
                List.of("key", "bit", "lower"));
        for (var order : orders) {
            var classes = originals(order.contains("lower") ? List.of(BitMath.class, VmMath.class, BitWide.class) : FIXTURES);
            try {
                for (var pass : order) classes = new LinkedHashMap<>(PASSES.get(pass).apply(classes));
                assertSameBehavior(load(classes));
            } catch (RuntimeException e) {
                throw new AssertionError(order.toString(), e);
            }
        }
    }

    @Test
    void multiplyBecomesNestedLoops() throws Exception {
        int deepest = 0;
        for (int seed = 0; seed < 8; seed++) {
            byte[] output = BitSerial.transform(originals(), seed).get(name(BitWide.class));
            for (var helper : calledBitHelpers(output, "product")) deepest = Math.max(deepest, loops(helper));
        }
        assertEquals(2, deepest);
    }

    @Test
    void everyEligibleOperationBecomesLoops() throws Exception {
        for (var fixture : List.of(BitVar.class, BitWide.class)) {
            byte[] output = BitSerial.transform(originals(), 3).get(name(fixture));
            var original = new ClassNode();
            new ClassReader(bytes(fixture)).accept(original, 0);
            for (var m : original.methods) {
                if (m.name.equals("<init>")) continue;
                var helpers = calledBitHelpers(output, m.name);
                assertTrue(helpers.stream().mapToInt(BitSerialTest::loops).sum() > 0, m.name + " has no loop");
            }
        }
    }

    @Test
    void largeChainIsHelperizedAndDoesNotBlockLaterMethods() throws Exception {
        String owner = "lockstitch/generated/BitsBudget";
        byte[] original = generatedBudgetClass(owner, 1300);
        var input = Map.of(owner, original);
        var transformed = BitSerial.transform(input, 4);
        byte[] output = transformed.get(owner);

        var helpers = bitHelpers(output);
        assertFalse(helpers.isEmpty());
        assertTrue(helpers.stream().mapToInt(m -> m.instructions.size()).sum() > 9000,
                "class must exceed the deleted instruction budget");
        assertTrue(method(output, "later").instructions.iterator().hasNext());
        assertTrue(java.util.stream.StreamSupport.stream(method(output, "later").instructions.spliterator(), false)
                .anyMatch(MethodInsnNode.class::isInstance), "later method was not transformed");
        assertTrue(helpers.stream().anyMatch(m -> m.instructions.size() > 3000),
                "the formerly over-budget expression must have one helper");

        Class<?> before = load(input).get(owner);
        Class<?> after = load(transformed).get(owner);
        for (int x : INTS) assertEquals(before.getMethod("heavy", int.class).invoke(null, x),
                after.getMethod("heavy", int.class).invoke(null, x));
        for (int a : INTS) for (int b : new int[]{0, 1, 7, 31, 32, -1}) {
            assertEquals(before.getMethod("later", int.class, int.class).invoke(null, a, b),
                    after.getMethod("later", int.class, int.class).invoke(null, a, b));
        }
    }

    @Test
    void helperNamesAndFlagsAreDeterministicAndCollisionSafe() {
        String owner = "lockstitch/generated/BitsNames";
        var input = Map.of(owner, generatedBudgetClass(owner, 20));
        var first = bitHelpers(BitSerial.transform(input, 77).get(owner));
        var second = bitHelpers(BitSerial.transform(input, 77).get(owner));
        assertEquals(first.stream().map(m -> m.name + m.desc).toList(),
                second.stream().map(m -> m.name + m.desc).toList());
        assertTrue(first.stream().noneMatch(m -> m.name.equals("$lockstitch$bits$0")));
        for (var helper : first) {
            int required = Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC;
            assertEquals(required, helper.access & required);
            assertEquals(0, helper.access & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED));
        }
    }

    @Test
    void wholePipelineVmLowersGeneratedHelpers() throws Exception {
        for (int seed = 0; seed < 3; seed++) {
            var input = originals(List.of(BitMath.class, VmMath.class, BitWide.class));
            var bit = BitSerial.transform(input, seed);
            var helperKeys = new HashSet<String>();
            for (var entry : bit.entrySet()) {
                for (var helper : bitHelpers(entry.getValue())) {
                    helperKeys.add(Lowering.key(entry.getKey(), helper));
                }
            }
            var lowering = Lowering.transform(bit);
            assertFalse(helperKeys.isEmpty());
            assertTrue(lowering.lowered().containsAll(helperKeys));
            assertSameBehavior(load(lowering.classes()));
        }
    }
}
