package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.lang.management.ManagementFactory;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.StreamSupport;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;

/** Child-first loading, outcome comparison, and bytecode coverage checks for generated programs. */
final class VerifierSupport {
    private VerifierSupport() {}

    private record Outcome(Object value, String thrownClass) {}

    static void assertVerifierEnabled() {
        assertTrue(ManagementFactory.getRuntimeMXBean().getInputArguments().contains("-Xverify:all"),
                "generated output must be exercised by the test JVM with -Xverify:all");
    }

    static void assertSameBehavior(GeneratedProgram program, Map<String, byte[]> transformed,
            int passSeed, String pipeline) throws Exception {
        Class<?> original = load(Map.of(program.internalName(), program.bytes()), program.binaryName());
        Class<?> copy = load(transformed, program.binaryName());
        assertNotSame(original, copy);
        Method[] methods = original.getDeclaredMethods();
        Arrays.sort(methods, Comparator.comparing(Method::getName).thenComparing(Method::toString));
        int compared = 0;
        for (Method method : methods) {
            if (!Modifier.isPublic(method.getModifiers()) || !Modifier.isStatic(method.getModifiers())
                    || method.isSynthetic()) continue;
            Method transformedMethod = copy.getDeclaredMethod(method.getName(), method.getParameterTypes());
            for (Object[] args : SeedCorpus.arguments(method.getParameterTypes())) {
                Outcome expected = invoke(method, args);
                Outcome actual = invoke(transformedMethod, args);
                String where = "program seed=" + program.seed() + ", pass seed=" + passSeed
                        + ", pipeline=" + pipeline + ", method=" + method.getName()
                        + ", args=" + Arrays.toString(args);
                assertEquals(expected, actual, where);
                compared++;
            }
        }
        assertTrue(compared >= 80, "too few generated behavior cases: " + compared);
    }

    private static Outcome invoke(Method method, Object[] args) {
        try {
            method.setAccessible(true);
            return new Outcome(method.invoke(null, args), null);
        } catch (InvocationTargetException e) {
            return new Outcome(null, e.getCause().getClass().getName());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static Class<?> load(Map<String, byte[]> classes, String binaryName) throws Exception {
        ClassLoader loader = new ClassLoader(VerifierSupport.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] bytes = classes.get(name.replace('.', '/'));
                if (bytes == null) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    Class<?> result = loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
                    if (resolve) resolveClass(result);
                    return result;
                }
            }
        };
        return Class.forName(binaryName, true, loader);
    }

    static void assertInputCoverage(GeneratedProgram program) {
        ClassNode node = read(program.bytes());
        Set<Integer> opcodes = opcodes(node);
        int[] required = {IADD, ISUB, IMUL, IAND, IOR, IXOR, INEG,
                LADD, LSUB, LMUL, LAND, LOR, LXOR, LNEG,
                ISHL, ISHR, IUSHR, LSHL, LSHR, LUSHR,
                I2B, I2C, I2S, I2L, L2I, IINC,
                IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, GOTO, INVOKESTATIC,
                IDIV, NEWARRAY, IALOAD, IASTORE, NEW, INVOKEDYNAMIC};
        for (int opcode : required) {
            assertTrue(opcodes.contains(opcode), "program seed=" + program.seed() + " misses opcode " + opcode);
        }
        assertTrue(node.methods.stream().anyMatch(m -> m.tryCatchBlocks != null && !m.tryCatchBlocks.isEmpty()),
                "program seed=" + program.seed() + " misses try/catch");
        long selfCalls = node.methods.stream().flatMap(m -> StreamSupport.stream(m.instructions.spliterator(), false))
                .filter(i -> i instanceof MethodInsnNode call && call.owner.equals(program.internalName())).count();
        assertTrue(selfCalls >= 4, "program seed=" + program.seed() + " misses same-class calls/recursion");
        assertTrue(node.methods.stream().anyMatch(m -> m.name.equals("<init>") && m.desc.equals("(I)V")));
    }

    static void assertUnsupportedShapesPreserved(GeneratedProgram program, byte[] transformed, String pipeline) {
        ClassNode node = read(transformed);
        Set<Integer> opcodes = opcodes(node);
        String where = "program seed=" + program.seed() + ", pipeline=" + pipeline;
        assertTrue(node.methods.stream().anyMatch(m -> m.name.equals("<init>") && m.desc.equals("(I)V")), where);
        assertTrue(node.methods.stream().anyMatch(m -> m.tryCatchBlocks != null && !m.tryCatchBlocks.isEmpty()), where);
        assertTrue(opcodes.contains(NEWARRAY), where + " lost array shape");
        assertTrue(opcodes.contains(NEW), where + " lost constructor call shape");
        assertTrue(node.methods.stream().flatMap(m -> StreamSupport.stream(m.instructions.spliterator(), false))
                .anyMatch(InvokeDynamicInsnNode.class::isInstance), where + " lost invokedynamic shape");
    }

    static void assertLoweringCoverage(GeneratedProgram program, Set<String> lowered, String pipeline) {
        String[] eligible = {"intExpr(II)I", "longExpr(JJ)J", "intShifts(I)I", "longShifts(J)J",
                "narrow(I)I", "diamond(II)I", "loop(I)I", "helper(II)I", "calls(II)I",
                "recurse(I)I", "rec(I)I", "constants(I)I"};
        for (String method : eligible) {
            assertTrue(lowered.contains(program.internalName() + "." + method),
                    "program seed=" + program.seed() + ", pipeline=" + pipeline
                            + " did not lower eligible " + method);
        }
        String[] unsupported = {"<init>(I)V", "tryCatch(I)I", "arrayAt(I)I", "construct(I)I",
                "concat(I)Ljava/lang/String;"};
        for (String method : unsupported) {
            assertFalse(lowered.contains(program.internalName() + "." + method),
                    "program seed=" + program.seed() + ", pipeline=" + pipeline
                            + " lowered unsupported " + method);
        }
    }

    private static ClassNode read(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
        return node;
    }

    private static Set<Integer> opcodes(ClassNode node) {
        var result = new HashSet<Integer>();
        node.methods.forEach(m -> m.instructions.forEach(i -> {
            if (i.getOpcode() >= 0) result.add(i.getOpcode());
        }));
        return result;
    }
}
