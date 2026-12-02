package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

final class KeyMethod {
    final ClassNode owner;
    final MethodNode original;
    final String keyedName;
    private final String keyedDescriptor;
    private final int delta;
    private final Map<KeyMethod, Integer> callerTags = new LinkedHashMap<>();
    private final Map<MethodInsnNode, KeyMethod> outgoing = new LinkedHashMap<>();

    KeyMethod(ClassNode owner, MethodNode original, String keyedName) {
        this.owner = owner;
        this.original = original;
        this.keyedName = keyedName;
        this.keyedDescriptor = keyedName == null ? null : appendKey(original.desc);
        this.delta = (owner.name + '.' + original.name + original.desc).hashCode() | 1;
    }

    static boolean hasCode(MethodNode m) {
        return (m.access & (ACC_NATIVE | ACC_ABSTRACT)) == 0;
    }

    private static int argumentSlots(MethodNode m) {
        int includingReceiver = Type.getArgumentsAndReturnSizes(m.desc) >>> 2;
        return includingReceiver - ((m.access & ACC_STATIC) == 0 ? 0 : 1);
    }

    static boolean supportsExtraArgument(MethodNode m) {
        return hasCode(m) && !m.name.equals("<clinit>") && argumentSlots(m) < 255;
    }

    static String appendKey(String descriptor) {
        Type[] args = Type.getArgumentTypes(descriptor);
        Type[] withKey = Arrays.copyOf(args, args.length + 1);
        withKey[args.length] = Type.INT_TYPE;
        return Type.getMethodDescriptor(Type.getReturnType(descriptor), withKey);
    }

    void connect(MethodInsnNode call, KeyMethod target) {
        outgoing.put(call, target);
        // Tag zero belongs to the original ABI, all other tags identify a caller.
        target.callerTags.computeIfAbsent(this, unused -> target.callerTags.size() + 1);
    }

    private int tagBits() {
        return Integer.SIZE - Integer.numberOfLeadingZeros(callerTags.size());
    }

    private int incomingFrom(KeyMethod caller, int seed) {
        return seed ^ (callerTags.get(caller) << (Integer.SIZE - tagBits()));
    }

    /**
     * Every block of the body gets its own key (see {@link KeyFlow}); constants and outgoing call keys are
     * decoded from the key local of their block. With {@code mba}, original int and long add, sub, xor, and
     * and or become MBA expressions that also use the key local.
     */
    void rewrite(int seed, boolean mba, boolean stub) {
        int bits = tagBits();
        // Valid incoming keys differ only in the high 'bits' positions. Shifting
        // them out gives one body key even on recursive or mutually recursive edges.
        int bodyKey = (seed << bits) + delta;
        boolean keyed = keyedName != null;
        MethodNode body = keyed ? moveBodyToImplementation(seed) : original;
        var rng = new Random(((long) seed << 32) ^ (owner.name + '.' + original.name + original.desc).hashCode());
        var outliner = new IntegralConstants.Outliner(owner);
        var flow = new KeyFlow(body, bodyKey, rng, outgoing.keySet(), stub, outliner);
        var arithmetic = new ArrayList<AbstractInsnNode>();
        if (mba) for (var insn : body.instructions) if (Mba.isRewritable(insn)) arithmetic.add(insn);

        IntegralConstants.encode(body, flow::source, flow::level, rng, outliner);
        int[] callStack = {0};
        outgoing.forEach((call, target) -> {
            var argument = new InsnList();
            callStack[0] = Math.max(callStack[0], IntegralConstants.decode(argument, target.incomingFrom(this, seed),
                    false, flow.source(call), rng, flow.level(call), outliner));
            body.instructions.insertBefore(call, argument);
            call.name = target.keyedName;
            call.desc = target.keyedDescriptor;
        });
        body.maxStack += callStack[0];
        flow.apply(keyed ? argumentSlots(original) : -1, seed, bits, delta);
        if (!arithmetic.isEmpty()) Mba.rewriteArithmetic(owner, body, arithmetic, flow.keySlot, rng, flow::hot,
                outliner);
    }

    private MethodNode moveBodyToImplementation(int seed) {
        // Keep the entire declaration (annotations, generic signature, varargs,
        // parameters, throws) on the original entry. Only Code moves to the helper.
        int access = (original.access & (ACC_PUBLIC | ACC_PRIVATE | ACC_PROTECTED | ACC_STATIC
                | ACC_FINAL | ACC_STRICT | ACC_SYNCHRONIZED)) | ACC_SYNTHETIC;
        var body = new MethodNode(access, keyedName, keyedDescriptor, null, null);
        body.instructions = original.instructions;
        body.tryCatchBlocks = original.tryCatchBlocks;
        body.localVariables = original.localVariables;
        body.visibleLocalVariableAnnotations = original.visibleLocalVariableAnnotations;
        body.invisibleLocalVariableAnnotations = original.invisibleLocalVariableAnnotations;
        body.maxStack = original.maxStack;
        body.maxLocals = original.maxLocals;
        owner.methods.add(body);
        KeyBody.bridge(original, owner.name, (owner.access & ACC_INTERFACE) != 0, body, seed);
        return body;
    }
}
