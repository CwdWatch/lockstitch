package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import lockstitch.fixtures.Guard;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;

class KeyHandlerTest {
    private static final String GUARD = Type.getInternalName(Guard.class);

    /** Makes the existing handler also protect the second division, which the source leaves unprotected. */
    private static byte[] extendRegion(byte[] bytes) {
        var node = new ClassNode();
        new ClassReader(bytes).accept(node, ClassReader.EXPAND_FRAMES);
        for (MethodNode m : node.methods) {
            if (m.tryCatchBlocks.size() != 1) continue;
            var divisions = new java.util.ArrayList<InsnNode>();
            for (var insn : m.instructions) if (insn.getOpcode() == Opcodes.IDIV) divisions.add((InsnNode) insn);
            assertEquals(2, divisions.size());
            var start = new LabelNode();
            var end = new LabelNode();
            m.instructions.insertBefore(divisions.get(1), start);
            m.instructions.insert(divisions.get(1), end);
            m.tryCatchBlocks.add(new TryCatchBlockNode(start, end, m.tryCatchBlocks.get(0).handler, "java/lang/ArithmeticException"));
        }
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        return writer.toByteArray();
    }

    private static Object run(Class<?> c, int x) throws Exception {
        try {
            return c.getMethod("run", int.class).invoke(null, x);
        } catch (InvocationTargetException e) {
            return "throws " + e.getCause().getClass().getName();
        }
    }

    @Test
    void handlerRejectsAnEntryFromABlockItDoesNotProtect() throws Exception {
        var plain = extendRegion(BehaviorSupport.bytes(Guard.class));
        assertEquals(-17, run(BehaviorSupport.define(Map.of(GUARD, plain), Guard.class), 6), "edit is valid without keys");
        for (int seed : new int[]{0, 1, 5, -99, 123456, Integer.MIN_VALUE}) {
            for (boolean mba : new boolean[]{false, true}) {
                var keyed = KeyThreading.transform(Map.of(GUARD, BehaviorSupport.bytes(Guard.class)), seed, java.util.Set.of(), mba);
                var ok = BehaviorSupport.define(keyed, Guard.class);
                assertEquals(103, run(ok, 1), "unedited keyed run");
                assertEquals(-17, run(ok, 0));
                var edited = BehaviorSupport.define(Map.of(GUARD, extendRegion(keyed.get(GUARD))), Guard.class);
                assertEquals(103, run(edited, 1));
                assertEquals(-17, run(edited, 0), "the protected region still reaches the handler");
                assertNotEquals(-17, run(edited, 6), "seed " + seed + ": entry from an unprotected block");
            }
        }
    }

    @Test
    void vmStubsAreKeyedAndKeepTheirAbi() throws Exception {
        String name = Type.getInternalName(VmMath.class);
        var lowering = Lowering.transform(Map.of(name, BehaviorSupport.bytes(VmMath.class)));
        int seed = 31;
        var keyed = KeyThreading.transform(lowering.classes(), seed, lowering.lowered(), true);
        var type = BehaviorSupport.define(keyed, VmMath.class);
        BehaviorSupport.assertSameBehavior(VmMath.class, type);

        Method impl = null;
        for (Method m : type.getDeclaredMethods()) {
            if (m.isSynthetic() && m.getReturnType() == int.class
                    && java.util.Arrays.equals(m.getParameterTypes(), new Class<?>[]{int.class, int.class, int.class})) {
                m.setAccessible(true);
                try {
                    if (m.invoke(null, 5, 9, seed).equals(VmMath.mix(5, 9))) impl = m;
                } catch (InvocationTargetException ignored) {
                }
            }
        }
        assertNotNull(impl, "the stub of mix has a keyed implementation");
        int differing = 0;
        for (int wrong : new int[]{seed ^ 0x10, seed + 1, seed ^ 0x40000000}) {
            try {
                if (!impl.invoke(null, 5, 9, wrong).equals(VmMath.mix(5, 9))) differing++;
            } catch (InvocationTargetException e) {
                differing++;
            }
        }
        assertEquals(3, differing);
    }

    @Test
    void keyedBodiesStaySmallWhenComputationsAreOutlined() throws Exception {
        var in = BehaviorSupport.bytes(lockstitch.fixtures.FlowMix.class);
        var out = KeyThreading.transform(Map.of(Type.getInternalName(lockstitch.fixtures.FlowMix.class), in), 7,
                java.util.Set.of(), true);
        var owner = new ClassNode();
        new ClassReader(out.values().iterator().next()).accept(owner, ClassReader.EXPAND_FRAMES);
        var bodies = owner.methods.stream().filter(m -> m.name.startsWith("$lockstitch$")
                && (m.access & Opcodes.ACC_PRIVATE) == 0).toList();
        var helpers = owner.methods.stream().filter(m -> m.name.startsWith("$lockstitch$")
                && (m.access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC))
                        == (Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC)).toList();
        assertFalse(bodies.isEmpty());
        assertFalse(helpers.isEmpty());
        assertTrue(bodies.stream().mapToInt(m -> m.instructions.size()).max().orElseThrow() < 300,
                "large pure expressions must not remain in keyed callers");
        assertTrue(out.values().iterator().next().length < 7 * in.length,
                "outlining must not make the class grow without bound");
    }
}
