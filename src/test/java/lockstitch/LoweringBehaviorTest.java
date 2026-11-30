package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

class LoweringBehaviorTest {
    @TempDir Path dir;

    private static final String NAME = Type.getInternalName(VmMath.class);
    private static final int[] INTS = {0, 1, -1, 2, 7, 12, 13, 31, 255, -128, 40000,
            Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678, -0x7654321};

    private static byte[] original() throws Exception {
        try (var in = VmMath.class.getResourceAsStream("VmMath.class")) {
            return in.readAllBytes();
        }
    }

    private static Class<?> define(byte[] bytes) throws Exception {
        var loader = new ClassLoader(LoweringBehaviorTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.equals(VmMath.class.getName())) return super.loadClass(name, resolve);
                Class<?> c = findLoadedClass(name);
                return c != null ? c : defineClass(name, bytes, 0, bytes.length);
            }
        };
        return Class.forName(VmMath.class.getName(), true, loader); // verified: -Xverify:all
    }

    private static void assertSameBehavior(Class<?> lowered) throws Exception {
        for (Method m : VmMath.class.getDeclaredMethods()) {
            Method copy = lowered.getDeclaredMethod(m.getName(), m.getParameterTypes());
            for (int a : INTS) {
                for (int b : INTS) {
                    Object[] args = switch (m.getParameterCount()) {
                        case 1 -> new Object[]{m.getName().equals("fact") ? a & 15 : m.getName().equals("sumSquares") ? a & 1023 : a};
                        default -> m.getParameterTypes()[0] == long.class
                                ? new Object[]{(long) a << 20 ^ b, (long) b << 20 ^ a} : new Object[]{a, b};
                    };
                    assertEquals(m.invoke(null, args), copy.invoke(null, args), m.getName() + List.of(args));
                }
            }
        }
    }

    @Test
    void selectsIntegralStaticMethodsAndKeepsCallersOnTheAbi() throws Exception {
        var node = new ClassNode();
        new ClassReader(original()).accept(node, ClassReader.EXPAND_FRAMES);
        var names = Lowering.select(node).stream().map(m -> m.name).toList();
        assertEquals(List.of("mix", "sumSquares", "both", "fact", "less", "narrow"), names);
    }

    @Test
    void loweredClassMatchesOriginal() throws Exception {
        var result = Lowering.transform(Map.of(NAME, original()));
        assertEquals(6, result.lowered().size());
        assertSameBehavior(define(result.classes().get(NAME)));
    }

    @Test
    void cliLowersThenThreadsKeysAndShipsTheRuntime() throws Exception {
        Path input = dir.resolve("in.jar"), output = dir.resolve("out.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(input))) {
            out.putNextEntry(new ZipEntry(NAME + ".class"));
            out.write(original());
            out.closeEntry();
        }
        assertEquals(0, Lockstitch.run(new String[]{"--seed", "77", input.toString(), output.toString()},
                new java.io.PrintStream(java.io.OutputStream.nullOutputStream()), System.err));
        // Parent is the platform loader, so both VmMath and StackVm come from the output JAR.
        try (var loader = new URLClassLoader(new java.net.URL[]{output.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            assertSameBehavior(Class.forName(VmMath.class.getName(), true, loader));
        }
    }

    private static MethodNode method(int access, String name, String desc, AbstractInsnNode... insns) {
        var m = new MethodNode(access, name, desc, null, null);
        for (var i : insns) m.instructions.add(i);
        return m;
    }

    @Test
    void rejectsExcludedShapes() {
        int s = ACC_STATIC;
        var handler = new LabelNode();
        var guarded = method(s, "t", "()I", handler, new InsnNode(ICONST_0), new InsnNode(IRETURN));
        guarded.tryCatchBlocks.add(new TryCatchBlockNode(handler, handler, handler, null));
        var bsm = new Handle(H_INVOKESTATIC, "x/B", "b", "()V", false);
        var rejected = List.of(
                method(s, "<clinit>", "()V", new InsnNode(RETURN)),
                method(0, "<init>", "()V", new InsnNode(RETURN)),
                method(s | ACC_NATIVE, "n", "()I"),
                method(s | ACC_ABSTRACT, "a", "()I"),
                guarded,
                method(s, "m", "(I)V", new InsnNode(ACONST_NULL), new InsnNode(MONITORENTER), new InsnNode(RETURN)),
                method(s, "d", "()V", new InvokeDynamicInsnNode("x", "()V", bsm), new InsnNode(RETURN)),
                method(s, "j", "()V", new JumpInsnNode(JSR, handler), handler, new InsnNode(RETURN)),
                method(0, "p", "()V", new MethodInsnNode(INVOKESPECIAL, "java/lang/Object", "hashCode", "()I"),
                        new InsnNode(RETURN)),
                method(s, "f", "(D)I", new InsnNode(ICONST_0), new InsnNode(IRETURN)),
                method(s, "v", "()I", new InsnNode(ICONST_1), new InsnNode(ICONST_1), new InsnNode(IDIV),
                        new InsnNode(IRETURN)));
        for (var m : rejected) assertFalse(Lowering.eligible(m), m.name);
        assertTrue(Lowering.eligible(method(s, "ok", "(J)J", new VarInsnNode(LLOAD, 0), new InsnNode(LRETURN))));
    }
}
