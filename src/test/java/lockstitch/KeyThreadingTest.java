package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;
import lockstitch.fixtures.Adjustment;
import lockstitch.fixtures.ExternalKeyEntry;
import lockstitch.fixtures.KeyBox;
import lockstitch.fixtures.KeyEntry;
import lockstitch.fixtures.KeySteps;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;

public class KeyThreadingTest {
    private static final ThreadLocal<List<Integer>> observed = ThreadLocal.withInitial(ArrayList::new);

    // Called by the test-only probe inserted before the first instruction of each keyed body.
    public static void observe(int incoming) {
        observed.get().add(incoming);
    }

    private static byte[] bytes(Class<?> type) throws IOException {
        try (var input = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
            assertNotNull(input);
            return input.readAllBytes();
        }
    }

    private static byte[] probe(byte[] bytes) {
        ClassReader reader = new ClassReader(bytes);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                var mv = super.visitMethod(access, name, desc, sig, ex);
                if ((access & ACC_SYNTHETIC) == 0) return mv;
                int keySlot;
                if ((access & ACC_STATIC) != 0 && desc.equals("(JDII)J")) keySlot = 5;
                else if (name.equals("<init>") && desc.equals("(II)V")) keySlot = 2;
                else return mv;
                return new MethodVisitor(ASM9, mv) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(ILOAD, keySlot);
                        super.visitMethodInsn(INVOKESTATIC, Type.getInternalName(KeyThreadingTest.class),
                                "observe", "(I)V", false);
                    }

                    @Override
                    public void visitMaxs(int stack, int locals) {
                        super.visitMaxs(Math.max(1, stack), locals);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    private static ClassLoader loader(int seed) throws IOException {
        var input = Map.of(Type.getInternalName(Adjustment.class), bytes(Adjustment.class),
                Type.getInternalName(KeyEntry.class), bytes(KeyEntry.class),
                Type.getInternalName(KeySteps.class), bytes(KeySteps.class),
                Type.getInternalName(KeyBox.class), bytes(KeyBox.class));
        var classes = new HashMap<>(KeyThreading.transform(input, seed));
        classes.replaceAll((name, bytes) -> probe(bytes));
        // This overriding class was deliberately unavailable to the transformer.
        classes.put(Type.getInternalName(ExternalKeyEntry.class), bytes(ExternalKeyEntry.class));
        return new ClassLoader(KeyThreadingTest.class.getClassLoader()) {
            @Override
            protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] bytes = classes.get(name.replace('.', '/'));
                if (bytes == null) return super.loadClass(name, resolve);
                Class<?> result = findLoadedClass(name);
                if (result == null) result = defineClass(name, bytes, 0, bytes.length);
                if (resolve) resolveClass(result);
                return result;
            }
        };
    }

    @Test
    void originalEntryForwardsUpdatedKeysAcrossClassesAndRecursion() throws Exception {
        int seed = Integer.MAX_VALUE - 10;
        long value = 1L << 40;
        List<Integer> firstRun = null;
        try {
            for (int i = 0; i < 2; i++) {
                var entry = loader(seed).loadClass(KeyEntry.class.getName());
                var start = entry.getMethod("start", long.class, double.class, int.class);
                observed.get().clear();
                assertEquals(KeyEntry.start(value, 3.5, 3), start.invoke(null, value, 3.5, 3));
                var keys = List.copyOf(observed.get());
                assertEquals(5, keys.size(), "entry and four calls of step");
                assertEquals(seed, keys.get(0).intValue());
                assertNotEquals(seed, keys.get(1).intValue(), "start forwards an updated key");
                assertNotEquals(keys.get(1), keys.get(2), "recursive edge has a different caller");
                if (firstRun != null) assertEquals(firstRun, keys, "repeat transformation with same seed");
                firstRun = keys;

                observed.get().clear();
                assertEquals(KeyEntry.start(value, 3.5, -1), start.invoke(null, value, 3.5, -1));
                assertEquals(keys.subList(0, 2), observed.get(), "fresh key and original catch path");

                observed.get().clear();
                var alternate = entry.getMethod("alternate", long.class, double.class, int.class);
                assertEquals(KeyEntry.alternate(value, 3.5, 0), alternate.invoke(null, value, 3.5, 0));
                assertEquals(2, observed.get().size());
                assertEquals(seed, observed.get().get(0).intValue());
                int alternateIncoming = observed.get().get(1);
                assertNotEquals(seed, alternateIncoming);
                assertNotEquals(keys.get(1).intValue(), alternateIncoming,
                        "start and alternate must supply distinct valid keys to the same step body");
            }
        } finally {
            observed.remove();
        }
    }

    @Test
    void decodedLiteralDependsOnLiveIncomingKey() throws Exception {
        int seed = 1001;
        var entry = loader(seed).loadClass(KeyEntry.class.getName());
        for (var name : List.of("literal", "wideLiteral")) {
            var original = KeyEntry.class.getMethod(name);
            var expected = original.invoke(null);
            assertEquals(expected, entry.getMethod(name).invoke(null));
            // Each literal method is the only static no-arg method with its return type.
            var impl = Arrays.stream(entry.getDeclaredMethods())
                    .filter(m -> m.isSynthetic() && Modifier.isStatic(m.getModifiers())
                            && !Modifier.isPrivate(m.getModifiers()) && m.getReturnType() == original.getReturnType()
                            && Arrays.equals(m.getParameterTypes(), new Class<?>[] {int.class}))
                    .findFirst().orElseThrow();
            impl.setAccessible(true);
            assertEquals(expected, impl.invoke(null, seed));
            assertNotEquals(expected, impl.invoke(null, seed ^ 1));
        }
    }

    @Test
    void invalidCallerKeyReachesDecodedLiteralInItsCallee() throws Exception {
        int seed = 805;
        var box = loader(seed).loadClass(KeyBox.class.getName());
        var forward = Arrays.stream(box.getDeclaredMethods())
                .filter(m -> m.isSynthetic() && !Modifier.isPrivate(m.getModifiers()) && m.getReturnType() == int.class
                        && Arrays.equals(m.getParameterTypes(), new Class<?>[] {int.class}))
                .findFirst().orElseThrow();
        forward.setAccessible(true);
        assertEquals(KeyEntry.literal(), forward.invoke(null, seed));
        assertNotEquals(KeyEntry.literal(), forward.invoke(null, seed ^ 1),
                "forward has no literal of its own; its outgoing key must depend on its incoming key");
    }

    @Test
    void constructorOverloadsKeepFinalFieldsAndAcceptDistinctCallerKeys() throws Exception {
        int seed = 987;
        var box = loader(seed).loadClass(KeyBox.class.getName());
        assertFalse(box.getConstructor(int.class).isSynthetic(), "existing overload keeps its ABI");
        assertTrue(box.getDeclaredConstructor(int.class, int.class).isSynthetic());
        var field = box.getField("value");
        assertTrue(Modifier.isFinal(field.getModifiers()));
        try {
            observed.get().clear();
            var left = box.getMethod("left", int.class).invoke(null, 11);
            var right = box.getMethod("right", int.class).invoke(null, 22);
            assertEquals(KeyBox.left(11).value, field.getInt(left));
            assertEquals(KeyBox.right(22).value, field.getInt(right));
            assertEquals(2, observed.get().size(), "each factory reaches the keyed (int) constructor");
            assertNotEquals(observed.get().get(0), observed.get().get(1));
            assertFalse(observed.get().contains(seed), "neither call should go through the root wrapper");

            // ()V cannot add an int (that descriptor is taken). It still chains to (I)V.
            assertEquals(KeyBox.empty().value, field.getInt(box.getMethod("empty").invoke(null)));
            assertEquals(new KeyBox().value, field.getInt(box.getConstructor().newInstance()));
            assertEquals(new KeyBox(42).value, field.getInt(box.getConstructor(int.class).newInstance(42)));
        } finally {
            observed.remove();
        }
    }

    @Test
    void openVirtualCallHonorsOverrideOutsideTransformationSet() throws Exception {
        var loader = loader(123);
        var entry = loader.loadClass(KeyEntry.class.getName());
        var external = loader.loadClass(ExternalKeyEntry.class.getName()).getConstructor().newInstance();
        assertEquals(20, entry.getMethod("use", entry).invoke(null, external));
        var iface = loader.loadClass(Adjustment.class.getName());
        var viaInterface = iface.getMethod("viaInterface", iface, int.class);
        assertEquals(11, viaInterface.invoke(null, entry.getConstructor().newInstance(), 10));
        assertEquals(20, viaInterface.invoke(null, external, 10));
        var ref = (IntUnaryOperator) iface.getMethod("reference", iface).invoke(null, external);
        assertEquals(20, ref.applyAsInt(10));
    }
}
