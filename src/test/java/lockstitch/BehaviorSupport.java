package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.objectweb.asm.Type;

/** Loads transformed classes in a fresh loader (tests run with -Xverify:all) and compares behavior. */
final class BehaviorSupport {
    private BehaviorSupport() {}

    static final int[] INTS = {0, 1, -1, 2, 3, 7, 12, 13, 31, 64, 255, -128, 1000, -50000, 40000,
            Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678, -0x7654321};

    static byte[] bytes(Class<?> type) throws Exception {
        try (var in = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
            return in.readAllBytes();
        }
    }

    static Class<?> define(Map<String, byte[]> classes, Class<?> type) throws Exception {
        var loader = new ClassLoader(BehaviorSupport.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] bytes = classes.get(name.replace('.', '/'));
                if (bytes == null) return super.loadClass(name, resolve);
                Class<?> c = findLoadedClass(name);
                return c != null ? c : defineClass(name, bytes, 0, bytes.length);
            }
        };
        return Class.forName(type.getName(), true, loader);
    }

    private static Object call(Method m, Object[] args) {
        try {
            m.setAccessible(true);
            return m.invoke(null, args);
        } catch (InvocationTargetException e) {
            return "throws " + e.getCause().getClass().getName();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** Every public static method with int/long parameters, over edge-case inputs. */
    static void assertSameBehavior(Class<?> original, Class<?> transformed) throws Exception {
        int compared = 0;
        for (Method m : original.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers()) || !Modifier.isPublic(m.getModifiers()) || m.isSynthetic()) continue;
            Method copy = transformed.getDeclaredMethod(m.getName(), m.getParameterTypes());
            for (List<Object> args : inputs(m.getParameterTypes())) {
                Object[] a = args.toArray();
                String name = m.getName() + args;
                if (m.getName().equals("fact")) a[0] = (int) a[0] & 15;
                if (m.getName().equals("sumSquares")) a[0] = (int) a[0] & 1023;
                assertEquals(call(m, a), call(copy, a), name);
                compared++;
            }
        }
        assertTrue(compared > 0);
    }

    private static List<List<Object>> inputs(Class<?>[] types) {
        List<List<Object>> out = List.of(List.of());
        for (Class<?> t : types) {
            List<List<Object>> next = new ArrayList<>();
            for (var prefix : out) {
                for (int i : INTS) {
                    var args = new ArrayList<>(prefix);
                    args.add(t == long.class ? (Object) (((long) i << 21) ^ (i * 0x9E3779B97F4A7C15L)) : (Object) i);
                    next.add(args);
                }
            }
            out = next;
        }
        return out;
    }
}
