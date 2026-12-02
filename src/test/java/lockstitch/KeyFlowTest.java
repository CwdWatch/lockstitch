package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.UnaryOperator;
import lockstitch.fixtures.FlowMix;
import lockstitch.fixtures.VmMath;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FrameNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodNode;

class KeyFlowTest {
    private static final Class<?>[] FIXTURES = {FlowMix.class, VmMath.class};

    private static Map<String, byte[]> input(Class<?> type) throws Exception {
        return Map.of(Type.getInternalName(type), BehaviorSupport.bytes(type));
    }

    @Test
    void keyedBodiesBehaveLikeTheOriginals() throws Exception {
        for (Class<?> type : FIXTURES) {
            for (int seed : new int[]{0, 1, -7, 123456789, Integer.MIN_VALUE}) {
                for (boolean mba : new boolean[]{false, true}) {
                    var out = KeyThreading.transform(input(type), seed, java.util.Set.of(), mba);
                    BehaviorSupport.assertSameBehavior(type, BehaviorSupport.define(out, type));
                }
            }
        }
    }

    @Test
    void twoArgumentEntryIsDeterministicAndSeedDependent() throws Exception {
        var in = input(FlowMix.class);
        String name = Type.getInternalName(FlowMix.class);
        assertArrayEquals(KeyThreading.transform(in, 3).get(name), KeyThreading.transform(in, 3).get(name));
        assertFalse(java.util.Arrays.equals(KeyThreading.transform(in, 3).get(name), KeyThreading.transform(in, 4).get(name)));
    }

    @Test
    void wrongEntryKeyBreaksEveryBranchyMethod() throws Exception {
        int seed = 4242;
        var keyed = BehaviorSupport.define(KeyThreading.transform(input(FlowMix.class), seed), FlowMix.class);
        int checked = 0;
        for (String name : new String[]{"classify", "dispatch", "loop", "guarded", "bits", "viaCtor"}) {
            Method original = null;
            for (Method m : FlowMix.class.getDeclaredMethods()) if (m.getName().equals(name)) original = m;
            Method impl = null;
            for (Method m : keyed.getDeclaredMethods()) {
                if (m.isSynthetic() && Modifier.isStatic(m.getModifiers()) && m.getReturnType() == original.getReturnType()
                        && m.getParameterCount() == original.getParameterCount() + 1) impl = m;
            }
            // Several synthetic implementations can share a signature; match the one the entry forwards to.
            int differing = 0;
            for (Method m : keyed.getDeclaredMethods()) {
                if (!m.isSynthetic() || !Modifier.isStatic(m.getModifiers()) || m.getParameterCount() != original.getParameterCount() + 1
                        || m.getReturnType() != original.getReturnType()) continue;
                Class<?>[] p = m.getParameterTypes();
                if (!java.util.Arrays.equals(java.util.Arrays.copyOf(p, p.length - 1), original.getParameterTypes())) continue;
                m.setAccessible(true);
                Object[] args = new Object[p.length];
                for (int i = 0; i < p.length; i++) args[i] = p[i] == long.class ? (Object) 77L : (Object) 5;
                Object expected = original.invoke(null, java.util.Arrays.copyOf(args, p.length - 1));
                args[p.length - 1] = seed;
                Object good;
                try { good = m.invoke(null, args); } catch (Exception e) { good = "throws"; }
                if (!expected.equals(good)) continue; // a different method with the same signature
                args[p.length - 1] = seed ^ 0x10;
                Object bad;
                try { bad = m.invoke(null, args); } catch (Exception e) { bad = "throws"; }
                if (!good.equals(bad)) differing++;
            }
            assertTrue(differing > 0, name);
            checked++;
        }
        assertEquals(6, checked);
    }

    @Test
    void estimatedSizeAboveFortyThousandStillUsesBlockKeys() {
        var owner = new ClassNode();
        owner.name = "lockstitch/LargeFlow";
        var method = new MethodNode(ACC_PRIVATE | ACC_STATIC, "large", "(I)I", null, null);
        owner.methods.add(method);
        for (int i = 0; i < 500; i++) {
            method.instructions.add(new InsnNode(ICONST_0));
            method.instructions.add(new InsnNode(POP));
        }
        var target = new LabelNode();
        method.instructions.add(new org.objectweb.asm.tree.VarInsnNode(ILOAD, 0));
        method.instructions.add(new JumpInsnNode(IFEQ, target));
        method.instructions.add(new InsnNode(ICONST_1));
        method.instructions.add(new InsnNode(IRETURN));
        method.instructions.add(target);
        method.instructions.add(new FrameNode(F_NEW, 1, new Object[]{INTEGER}, 0, new Object[0]));
        method.instructions.add(new InsnNode(ICONST_2));
        method.instructions.add(new InsnNode(IRETURN));
        method.maxStack = 1;
        method.maxLocals = 1;

        var outliner = new IntegralConstants.Outliner(owner);
        var flow = new KeyFlow(method, 123, new Random(4), Set.of(), false, outliner);
        assertFalse(flow.flat, "estimated bytecode size is not a semantic/frame hazard");
        flow.apply(-1, 7, 0, 116);
        assertTrue(method.maxLocals >= 2);
    }

}
