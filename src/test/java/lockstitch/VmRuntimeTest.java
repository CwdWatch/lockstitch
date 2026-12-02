package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import lockstitch.fixtures.BitMath;
import lockstitch.fixtures.BitWide;
import lockstitch.fixtures.FlowMix;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

class VmRuntimeTest {
    private static final Class<?>[] FIXTURES = {VmMath.class, FlowMix.class, BitMath.class, BitWide.class};

    private static Map<String, byte[]> input(Class<?> type) throws Exception {
        return Map.of(Type.getInternalName(type), BehaviorSupport.bytes(type));
    }

    private static boolean isProgramHolder(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return node.fields.stream().anyMatch(field -> field.name.equals("CODE"));
    }

    private static final long[] LONGS = {0, 1, -1, 5, Long.MAX_VALUE, Long.MIN_VALUE, 0x123456789ABCDEFL,
            -0x7654321FEDCBAL, Integer.MIN_VALUE, 1L << 32};

    private static Object call(Method m, Object[] args) throws Exception {
        try {
            return m.invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            return e.getCause().getClass();
        }
    }

    /** Same results (and exceptions) as the original for static methods over edge inputs. */
    private static void same(Class<?> original, Map<String, byte[]> classes) throws Exception {
        Class<?> copy = BehaviorSupport.define(classes, original);
        for (Method m : original.getDeclaredMethods()) {
            if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
            Method t = copy.getDeclaredMethod(m.getName(), m.getParameterTypes());
            boolean small = m.getName().equals("fact") || m.getName().equals("sumSquares") || m.getName().equals("loop");
            for (int i = 0; i < 300; i++) {
                var types = m.getParameterTypes();
                var args = new Object[types.length];
                for (int k = 0; k < types.length; k++) {
                    int pick = Math.floorMod(i * 31 + k * 17, 1 << 20);
                    if (types[k] == int.class) args[k] = BehaviorSupport.INTS[pick % BehaviorSupport.INTS.length];
                    else if (types[k] == long.class) args[k] = LONGS[pick % LONGS.length];
                    else args[k] = "s" + pick % 5;
                }
                if (small) args[0] = ((Integer) args[0]) & 15;
                assertEquals(call(m, args), call(t, args), m.getName() + java.util.Arrays.deepToString(args));
            }
        }
    }

    @Test
    void randomizedVmMatchesOriginalForSeveralSeeds() throws Exception {
        for (long seed : new long[]{1, 2, 77}) {
            var result = Lowering.transform(input(VmMath.class), seed);
            var classes = new HashMap<>(result.classes());
            classes.put(result.runtime().name(), result.runtime().bytes());
            same(VmMath.class, classes);
        }
    }

    @Test
    void bitLoopsThenVmMatchOriginal() throws Exception {
        for (Class<?> type : FIXTURES) {
            for (int seed : new int[]{3, 11}) {
                var serial = BitSerial.transform(input(type), seed);
                var result = Lowering.transform(serial, seed);
                assertFalse(result.lowered().isEmpty(), type.getSimpleName());
                var classes = new HashMap<>(result.classes());
                classes.put(result.runtime().name(), result.runtime().bytes());
                same(type, classes);
            }
        }
    }

    @Test
    void fullPipelineMatchesOriginalAndIsDeterministic() throws Exception {
        for (Class<?> type : FIXTURES) {
            var first = Lockstitch.protect(input(type), 5, new java.util.HashSet<>());
            var second = Lockstitch.protect(input(type), 5, new java.util.HashSet<>());
            assertEquals(first.keySet(), second.keySet());
            first.forEach((name, bytes) -> assertArrayEquals(bytes, second.get(name), name));
            same(type, first);
        }
    }

    @Test
    void largeProgramsExecuteAcrossBoundedFillersAndComponents() throws Exception {
        var serial = BitSerial.transform(input(BitWide.class), 4);
        var result = Lowering.transform(serial, 4);
        var support = result.classes().keySet().stream().filter(name -> !serial.containsKey(name)).toList();
        var companions = support.stream().filter(name -> isProgramHolder(result.classes().get(name))).toList();
        assertTrue(companions.size() > 1, "independent methods use separate programs");
        int fillers = 0;
        long supportBytes = 0;
        for (String name : support) {
            byte[] bytes = result.classes().get(name);
            supportBytes += bytes.length;
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            fillers += node.methods.stream().filter(m -> m.desc.equals("([BI)V")).count();
        }
        assertTrue(fillers > companions.size(), "large programs use multiple bounded fillers");

        var owner = new ClassNode();
        new ClassReader(result.classes().get(Type.getInternalName(BitWide.class))).accept(owner, 0);
        for (var method : owner.methods) for (var insn : method.instructions) {
            assertFalse(insn instanceof org.objectweb.asm.tree.LdcInsnNode ldc && ldc.cst instanceof String);
            if (insn instanceof MethodInsnNode call) {
                assertFalse(call.owner.equals("java/lang/String") && call.name.equals("concat"));
                assertFalse(call.name.equals("getBytes"));
            }
        }
        var executable = new HashMap<>(result.classes());
        executable.put(result.runtime().name(), result.runtime().bytes());
        Class<?> copy = BehaviorSupport.define(executable, BitWide.class);
        for (Method method : BitWide.class.getDeclaredMethods()) {
            Object[] args = java.util.Arrays.stream(method.getParameterTypes())
                    .map(type -> type == long.class ? (Object) 0x123456789ABCDEFL : (Object) 17).toArray();
            assertEquals(method.invoke(null, args), copy.getDeclaredMethod(method.getName(), method.getParameterTypes())
                    .invoke(null, args), method.getName());
        }
        System.out.println("BitWide VM companions=" + companions.size() + ", fillers=" + fillers
                + ", support class bytes=" + supportBytes);
    }

    @Test
    void programCodeIsCachedAndUnrelatedMethodsAreSeparate() throws Exception {
        var result = Lowering.transform(input(VmMath.class), 23);
        var companions = result.classes().entrySet().stream()
                .filter(entry -> !entry.getKey().equals(Type.getInternalName(VmMath.class)))
                .filter(entry -> isProgramHolder(entry.getValue())).map(Map.Entry::getKey).toList();
        assertEquals(5, companions.size()); // mix+both, and four unrelated components
        var classes = new HashMap<>(result.classes());
        classes.put(result.runtime().name(), result.runtime().bytes());
        Class<?> copy = BehaviorSupport.define(classes, VmMath.class);
        Class<?> holder = copy.getClassLoader().loadClass(companions.get(0).replace('/', '.'));
        var code = holder.getDeclaredField("CODE");
        code.setAccessible(true);
        Object before = code.get(null);
        assertEquals(VmMath.mix(7, 9), copy.getDeclaredMethod("mix", int.class, int.class).invoke(null, 7, 9));
        assertEquals(VmMath.mix(11, -3), copy.getDeclaredMethod("mix", int.class, int.class).invoke(null, 11, -3));
        assertSame(before, code.get(null));
    }

    @Test
    void weakComponentsKeepMutualRecursionTogether() {
        var even = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_STATIC, "even", "(I)I", null, null);
        var odd = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_STATIC, "odd", "(I)I", null, null);
        var lone = new org.objectweb.asm.tree.MethodNode(Opcodes.ACC_STATIC, "lone", "()I", null, null);
        even.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "p/R", "odd", "(I)I", false));
        odd.instructions.add(new MethodInsnNode(Opcodes.INVOKESTATIC, "p/R", "even", "(I)I", false));
        var parts = Lowering.components(List.of(even, odd, lone));
        assertEquals(2, parts.size());
        assertEquals(List.of(even, odd), parts.get(0));
        assertEquals(List.of(lone), parts.get(1));
    }

    @Test
    void runtimeNamesAreDeterministicAndSkipCollisions() throws Exception {
        long seed = 91;
        var transformed = Lowering.transform(input(VmMath.class), seed);
        assertTrue(transformed.runtime().name().startsWith("lockstitch/fixtures/"));
        assertFalse(transformed.classes().containsKey(transformed.runtime().name()));
        String first = VmRuntime.params(new Random(seed), "p", new java.util.HashSet<>()).name();
        var occupied = new java.util.HashSet<String>();
        occupied.add(first);
        String next = VmRuntime.params(new Random(seed), "p", occupied).name();
        assertNotEquals(first, next);
        assertTrue(next.startsWith("p/"));
        assertEquals(next, VmRuntime.params(new Random(seed), "p", new java.util.HashSet<>(java.util.Set.of(first))).name());
    }

    /** Decoy handlers reference real methods that no real path calls from the interpreter. */
    @Test
    void decoyHandlersCallRealMethods() throws Exception {
        var result = Lowering.transform(input(VmMath.class), 9);
        var node = new ClassNode();
        new ClassReader(result.runtime().bytes()).accept(node, 0);
        int calls = 0;
        for (var m : node.methods) {
            for (var insn : m.instructions) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(Type.getInternalName(VmMath.class))) calls++;
            }
        }
        assertTrue(calls > 0);
        // The interpreter has many more handlers than the 30 real ones.
        int switchKeys = 0;
        for (var m : node.methods) {
            for (var insn : m.instructions) {
                if (insn instanceof org.objectweb.asm.tree.LookupSwitchInsnNode sw) switchKeys = sw.keys.size();
            }
        }
        assertTrue(switchKeys >= 2 * 30, "handlers " + switchKeys);
    }

    private static final long[] EDGES = {0, 1, -1, 2, 3, 7, 8, Long.MAX_VALUE, Long.MIN_VALUE, 0xFFFF, 0x10000,
            0x5555555555555555L, 0xAAAAAAAAAAAAAAAAL, Integer.MAX_VALUE, Integer.MIN_VALUE};

    private static void forPairs(java.util.function.BiConsumer<Long, Long> check) {
        for (long x = -300; x <= 300; x++) for (long y = -300; y <= 300; y++) check.accept(x, y);
        for (long x : EDGES) for (long y : EDGES) check.accept(x, y);
        var r = new Random(1);
        for (int i = 0; i < 200_000; i++) check.accept(r.nextLong(), r.nextLong());
        for (int i = 0; i < 20_000; i++) check.accept((long) r.nextInt(), (long) r.nextInt());
    }

    @Test
    void opaquePredicatesAreAlwaysTrue() throws Exception {
        var predicates = new java.util.ArrayList<Method>();
        for (Method m : StackVm.class.getDeclaredMethods()) {
            if (m.getReturnType() == boolean.class && m.getParameterCount() == 2) {
                m.setAccessible(true);
                predicates.add(m);
            }
        }
        assertEquals(9, predicates.size());
        for (Method m : predicates) {
            forPairs((x, y) -> {
                try {
                    if (!(Boolean) m.invoke(null, x, y)) fail(m.getName() + "(" + x + "," + y + ")");
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
            });
        }
    }

    /** Squares mod 8 and 7y^2 - 1 mod 8: the facts the predicates rely on, over all residues. */
    @Test
    void residueFactsHold() {
        for (int x = 0; x < 8; x++) {
            int sq = x * x & 7;
            assertTrue(sq == 0 || sq == 1 || sq == 4);
            for (int y = 0; y < 8; y++) assertNotEquals(sq, (7 * y * y - 1) & 7);
        }
    }

    @Test
    void mbaVariantsEqualXor() {
        forPairs((x, y) -> {
            int a = x.intValue(), b = y.intValue();
            assertEquals(a ^ b, StackVm.x0(a, b));
            assertEquals(a ^ b, StackVm.x1(a, b));
            assertEquals(a ^ b, StackVm.x2(a, b));
            assertEquals(a ^ b, StackVm.x3(a, b));
            assertEquals(x ^ y, StackVm.l0(x, y));
            assertEquals(x ^ y, StackVm.l1(x, y));
            assertEquals(x ^ y, StackVm.l2(x, y));
            assertEquals(x ^ y, StackVm.l3(x, y));
        });
    }
}
