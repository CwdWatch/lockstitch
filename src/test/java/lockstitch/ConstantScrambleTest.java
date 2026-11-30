package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lockstitch.fixtures.Adjustment;
import lockstitch.fixtures.KeyBox;
import lockstitch.fixtures.KeyEntry;
import lockstitch.fixtures.KeySteps;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

class ConstantScrambleTest {
    private static final Class<?>[] FIXTURES = {VmMath.class, KeySteps.class, KeyEntry.class, Adjustment.class, KeyBox.class};
    private static final int[] INTS = {0, 1, -1, 2, 7, 12, 13, 31, 255, -128, 40000,
            Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678, -0x7654321};

    private record State(Map<String, byte[]> classes, Set<String> lowered) {}

    private static Map<String, byte[]> originals() throws IOException {
        var m = new LinkedHashMap<String, byte[]>();
        for (Class<?> c : FIXTURES) {
            try (var in = c.getResourceAsStream("/" + Type.getInternalName(c) + ".class")) {
                m.put(Type.getInternalName(c), in.readAllBytes());
            }
        }
        return m;
    }

    private static State scramble(State s, int seed) {
        return new State(ConstantScramble.transform(s.classes, seed), s.lowered);
    }

    private static State lower(State s) {
        var r = Lowering.transform(s.classes);
        return new State(r.classes(), r.lowered());
    }

    private static State thread(State s, int seed) {
        return new State(KeyThreading.transform(s.classes, seed, s.lowered), s.lowered);
    }

    private static ClassLoader loader(Map<String, byte[]> classes) {
        return new ClassLoader(ConstantScrambleTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] b = classes.get(name.replace('.', '/'));
                if (b == null) return super.loadClass(name, resolve);
                Class<?> c = findLoadedClass(name);
                return c != null ? c : defineClass(name, b, 0, b.length);
            }
        };
    }

    /** Results of every public static fixture method over edge-case inputs, as strings. */
    private static List<String> observe(Map<String, byte[]> classes) throws Exception {
        var out = new ArrayList<String>();
        var loader = loader(classes);
        Class<?> entry = Class.forName(KeyEntry.class.getName(), true, loader);
        for (Class<?> fixture : FIXTURES) {
            Class<?> c = Class.forName(fixture.getName(), true, loader); // verified: -Xverify:all
            for (Method m : fixture.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isStatic(m.getModifiers())) continue;
                Method copy = java.util.Arrays.stream(c.getDeclaredMethods())
                        .filter(x -> x.getName().equals(m.getName()) && x.getParameterCount() == m.getParameterCount())
                        .findFirst().orElseThrow();
                for (int a : INTS) {
                    for (int b : INTS) {
                        Object[] args = args(m, a, b, entry);
                        if (args == null) continue;
                        String r;
                        try {
                            Object v = copy.invoke(null, args);
                            r = v != null && v.getClass().getSimpleName().equals("KeyBox")
                                    ? "box" + v.getClass().getField("value").get(v) : String.valueOf(v);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            r = e.getCause().getClass().getName();
                        }
                        out.add(m.getName() + (args.length > 0 && args[0] != null && args[0].getClass().getName().startsWith("lockstitch.fixtures")
                                ? "[receiver," + (args.length > 1 ? args[1] : "") + "]" : java.util.Arrays.toString(args)) + "=" + r);
                    }
                }
            }
        }
        java.util.Collections.sort(out);
        return out;
    }

    private static void assertSame(List<String> expected, List<String> actual, String why) {
        assertEquals(expected.size(), actual.size(), why);
        for (int i = 0; i < expected.size(); i++) assertEquals(expected.get(i), actual.get(i), why);
    }

    private static Object[] args(Method m, int a, int b, Class<?> entry) throws Exception {
        Class<?>[] t = m.getParameterTypes();
        String n = m.getName();
        if (t.length == 0) return new Object[0];
        if (t[0] == KeyEntry.class || t[0] == Adjustment.class) {
            if (n.equals("reference")) return null;
            Object receiver = entry.getDeclaredConstructor().newInstance();
            return t.length == 1 ? new Object[]{receiver} : new Object[]{receiver, a};
        }
        if (t.length == 3) return new Object[]{(long) a << 20 ^ b, (double) b, a & 7};
        if (t[0] == long.class) return new Object[]{(long) a << 20 ^ b, (long) b << 20 ^ a};
        if (n.equals("fact")) return new Object[]{a & 15};
        if (n.equals("sumSquares")) return new Object[]{a & 1023};
        return t.length == 1 ? new Object[]{a} : new Object[]{a, b};
    }

    @Test
    void scrambledClassesBehaveLikeTheOriginals() throws Exception {
        var start = new State(originals(), Set.of());
        var expected = observe(start.classes);
        assertTrue(expected.size() > 500);
        for (int seed : new int[]{1, 99}) {
            var scrambled = scramble(start, seed);
            assertNotEquals(start.classes.get("lockstitch/fixtures/VmMath").length,
                    scrambled.classes.get("lockstitch/fixtures/VmMath").length);
            assertSame(expected, observe(scrambled.classes), "seed " + seed);
        }
    }

    @Test
    void outputIsDeterministicAndVariesWithSeed() throws Exception {
        var in = originals();
        var a = ConstantScramble.transform(in, 5);
        var b = ConstantScramble.transform(in, 5);
        var c = ConstantScramble.transform(in, 6);
        a.forEach((k, v) -> assertArrayEquals(v, b.get(k)));
        assertFalse(java.util.Arrays.equals(a.get("lockstitch/fixtures/VmMath"), c.get("lockstitch/fixtures/VmMath")));
    }

    @Test
    void composesWithLoweringAndKeyThreadingInBothOrders() throws Exception {
        var start = new State(originals(), Set.of());
        var expected = observe(start.classes);
        var pipelines = Map.<String, java.util.function.Function<State, State>>of(
                "lower,scramble", s -> scramble(lower(s), 3),
                "scramble,lower", s -> lower(scramble(s, 3)),
                "thread,scramble", s -> scramble(thread(s, 4), 3),
                "scramble,thread", s -> thread(scramble(s, 3), 4),
                "lower,thread,scramble", s -> scramble(thread(lower(s), 4), 3),
                "scramble,lower,thread", s -> thread(lower(scramble(s, 3)), 4));
        for (var p : pipelines.entrySet()) {
            assertSame(expected, observe(p.getValue().apply(start).classes), p.getKey());
        }
    }

    @Test
    void largerRealClassesStillVerify() throws Exception {
        var in = new LinkedHashMap<String, byte[]>();
        for (Class<?> c : new Class<?>[]{StackVm.class, Lowering.class, KeyMethod.class, KeyThreading.class}) {
            try (var s = c.getResourceAsStream("/" + Type.getInternalName(c) + ".class")) {
                in.put(Type.getInternalName(c), s.readAllBytes());
            }
        }
        var out = ConstantScramble.transform(in, 11);
        var loader = loader(out);
        for (String name : out.keySet()) {
            Class.forName(name.replace('/', '.'), false, loader).getDeclaredMethods();
            Class.forName(name.replace('/', '.'), true, loader); // links and verifies every method
        }
    }
}
