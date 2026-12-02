package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Lowers eligible method bodies into StackVm instruction streams. All lowered methods of
 * a class share one stream, so static calls between them become VM CALLs. Each lowered
 * method keeps its declaration; its body becomes a call to {@link StackVm#exec}.
 *
 * int values live in long slots and guarantee only their low 32 bits. They are
 * sign-extended (SEXT) only where the high bits are observed: zero tests, comparisons
 * and I2L. long values are always exact.
 */
final class Lowering {
    private Lowering() {}

    /** {@code lowered} holds {@link #key} ids of every rewritten method; runtime is null if none were. */
    record Result(Map<String, byte[]> classes, Set<String> lowered, Runtime runtime) {}

    /** The interpreter class the program companions call. */
    record Runtime(String name, byte[] bytes) {}

    static String key(String owner, MethodNode m) {
        return owner + '.' + m.name + m.desc;
    }

    /** Unrandomized mode: fixed opcodes, no decoys, the template interpreter itself. */
    static Result transform(Map<String, byte[]> classes) {
        return transform(classes, null, 0, Selection.ALL);
    }

    static Result transform(Map<String, byte[]> classes, long seed) {
        return transform(classes, new Random(seed), seed, Selection.ALL);
    }

    static Result transform(Map<String, byte[]> classes, long seed, Selection selection) {
        return transform(classes, new Random(seed), seed, selection);
    }

    private static Result transform(Map<String, byte[]> classes, Random build, long seed, Selection selection) {
        var nodes = new LinkedHashMap<String, ClassNode>();
        var picked = new HashMap<String, List<MethodNode>>();
        classes.forEach((name, bytes) -> {
            var owner = new ClassNode();
            new ClassReader(bytes).accept(owner, ClassReader.EXPAND_FRAMES);
            List<MethodNode> selected = select(owner, selection);
            if (selected.isEmpty()) return;
            nodes.put(name, owner);
            picked.put(name, selected);
        });
        if (nodes.isEmpty()) return new Result(classes, Set.of(), null);

        var owners = nodes.entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        var targets = new ArrayList<VmRuntime.Target>();
        for (var item : owners) {
            var owner = item.getValue();
            if ((owner.access & ACC_PUBLIC) == 0) continue;
            for (var m : picked.get(item.getKey())) {
                if ((m.access & ACC_PUBLIC) != 0 && CALLABLE.contains(m.desc)) {
                    targets.add(new VmRuntime.Target(owner.name, m.name, m.desc));
                }
            }
        }

        var usedNames = new HashSet<String>(classes.keySet());
        for (var owner : nodes.values()) usedNames.add(owner.name);
        String runtimePackage = packageName(owners.get(0).getValue().name);
        var params = build == null ? VmRuntime.TEMPLATE : VmRuntime.params(build, runtimePackage, usedNames);
        Runtime runtime;
        if (build == null) {
            try (var in = StackVm.class.getResourceAsStream("StackVm.class")) {
                runtime = new Runtime(params.name(), in.readAllBytes());
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        } else {
            runtime = new Runtime(params.name(), VmRuntime.generate(params, targets, new Random(build.nextLong())));
        }

        var output = new LinkedHashMap<String, byte[]>(classes);
        var lowered = new HashSet<String>();
        var nameRandom = new Random(seed ^ 0x6A09E667F3BCC909L);
        for (var item : owners) {
            String name = item.getKey();
            ClassNode owner = item.getValue();
            int componentIndex = 0;
            for (var component : components(picked.get(name))) {
                long programId = seed * 31 + owner.name.hashCode() * 0x9E3779B97F4A7C15L + componentIndex++;
                var rnd = new Random(programId);
                var stream = new Stream(owner.name, component, build == null ? null : rnd);
                byte[] plain = stream.bytes();
                long streamSeed = rnd.nextLong();
                var entries = new HashSet<Integer>();
                for (var m : component) entries.add(stream.entry(m));
                byte[] code = VmRuntime.encrypt(plain, entries, params, streamSeed, rnd);
                String ownerPackage = packageName(owner.name);
                String companion = VmRuntime.uniqueName(nameRandom, ownerPackage, "$Lockstitch", 6, usedNames);
                var dataNames = new ArrayList<String>();
                for (int i = 0; i < VmProgram.dataClassCount(code.length); i++) {
                    dataNames.add(VmRuntime.uniqueName(nameRandom, ownerPackage, "$LockstitchData", 6, usedNames));
                }
                output.putAll(VmProgram.generate(companion, dataNames, code, runtime.name(), params.exec()));
                for (var m : component) {
                    stub(m, VmRuntime.entry(stream.entry(m), streamSeed), streamSeed, companion, rnd);
                    lowered.add(key(owner.name, m));
                }
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            owner.accept(writer);
            output.put(name, writer.toByteArray());
        }
        return new Result(output, lowered, runtime);
    }

    private static String packageName(String internalName) {
        int slash = internalName.lastIndexOf('/');
        return slash < 0 ? "" : internalName.substring(0, slash);
    }

    /** Weak components of the selected in-owner static call graph, in declaration order. */
    static List<List<MethodNode>> components(List<MethodNode> methods) {
        var adjacent = new LinkedHashMap<MethodNode, List<MethodNode>>();
        for (var method : methods) adjacent.put(method, new ArrayList<>());
        for (var method : methods) {
            for (var insn : method.instructions) {
                if (!(insn instanceof MethodInsnNode call)) continue;
                MethodNode target = find(methods, call);
                if (target != null && target != method) {
                    adjacent.get(method).add(target);
                    adjacent.get(target).add(method);
                }
            }
        }
        var seen = new HashSet<MethodNode>();
        var result = new ArrayList<List<MethodNode>>();
        for (var first : methods) {
            if (!seen.add(first)) continue;
            var members = new LinkedHashSet<MethodNode>();
            var work = new ArrayList<MethodNode>();
            work.add(first);
            while (!work.isEmpty()) {
                var method = work.remove(work.size() - 1);
                members.add(method);
                for (var next : adjacent.get(method)) if (seen.add(next)) work.add(next);
            }
            var ordered = new ArrayList<MethodNode>();
            for (var method : methods) if (members.contains(method)) ordered.add(method);
            result.add(ordered);
        }
        return result;
    }

    private static final Set<String> CALLABLE = Set.of("(I)I", "(II)I", "(J)J", "(JJ)J");

    /** Lowers one method whose calls, if any, are to itself. Returns the plain stream; its entry is offset 0. */
    static byte[] lower(MethodNode method) {
        return new Stream(null, List.of(method), null).bytes();
    }

    /** Per-method part of eligibility; {@link #select} adds the call-graph condition. */
    static boolean eligible(MethodNode m) {
        if (m.name.equals("<init>") || m.name.equals("<clinit>")) return false;
        if ((m.access & ACC_STATIC) == 0 || (m.access & (ACC_NATIVE | ACC_ABSTRACT)) != 0) return false;
        if (m.tryCatchBlocks != null && !m.tryCatchBlocks.isEmpty()) return false;
        for (Type t : Type.getArgumentTypes(m.desc)) if (!integral(t)) return false;
        Type result = Type.getReturnType(m.desc);
        if (result.getSort() != Type.VOID && !integral(result)) return false;
        for (var insn : m.instructions) {
            if (!supported(insn)) return false;
            if (insn.getOpcode() == LCMP && !isIf(real(insn.getNext()))) return false;
        }
        return true;
    }

    /** Eligible methods whose static calls all target other selected methods of owner. */
    static List<MethodNode> select(ClassNode owner) {
        return select(owner, Selection.ALL);
    }

    static List<MethodNode> select(ClassNode owner, Selection selection) {
        var selected = new LinkedHashSet<MethodNode>();
        for (var m : owner.methods) if (eligible(m) && selection.allows(owner.name, m, Pass.VM)) selected.add(m);
        boolean changed = true;
        while (changed) {
            changed = selected.removeIf(m -> {
                for (var insn : m.instructions) {
                    if (insn instanceof MethodInsnNode call
                            && (!call.owner.equals(owner.name) || find(selected, call) == null)) return true;
                }
                return false;
            });
        }
        return new ArrayList<>(selected);
    }

    private static boolean integral(Type t) {
        return switch (t.getSort()) {
            case Type.BOOLEAN, Type.BYTE, Type.SHORT, Type.CHAR, Type.INT, Type.LONG -> true;
            default -> false;
        };
    }

    private static boolean supported(AbstractInsnNode insn) {
        if (insn instanceof LabelNode || insn instanceof LineNumberNode || insn instanceof FrameNode) return true;
        if (insn instanceof LdcInsnNode ldc) return ldc.cst instanceof Integer || ldc.cst instanceof Long;
        int op = insn.getOpcode();
        return switch (op) {
            case NOP, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5,
                    LCONST_0, LCONST_1, BIPUSH, SIPUSH, ILOAD, LLOAD, ISTORE, LSTORE, IINC, POP, DUP,
                    IADD, LADD, ISUB, LSUB, IMUL, LMUL, IAND, LAND, IOR, LOR, IXOR, LXOR, INEG, LNEG,
                    ISHL, ISHR, IUSHR, LSHL, LSHR, LUSHR, I2L, L2I, I2B, I2C, I2S, LCMP,
                    IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE,
                    IF_ICMPGT, IF_ICMPLE, GOTO, IRETURN, LRETURN, RETURN, INVOKESTATIC -> true;
            default -> false;
        };
    }

    private static boolean isIf(AbstractInsnNode insn) {
        return insn != null && insn.getOpcode() >= IFEQ && insn.getOpcode() <= IFLE;
    }

    private static AbstractInsnNode real(AbstractInsnNode insn) {
        while (insn instanceof LineNumberNode) insn = insn.getNext();
        return insn;
    }

    private static MethodNode find(Iterable<MethodNode> methods, MethodInsnNode call) {
        for (var m : methods) if (m.name.equals(call.name) && m.desc.equals(call.desc)) return m;
        return null;
    }

    private static void stub(MethodNode m, int entry, long seed, String companion, Random rnd) {
        Type[] args = Type.getArgumentTypes(m.desc);
        var body = new InsnList();
        body.add(new LdcInsnNode(entry));
        body.add(new LdcInsnNode(args.length));
        body.add(new IntInsnNode(NEWARRAY, T_LONG));
        int slot = 0;
        for (int k = 0; k < args.length; k++) {
            body.add(new InsnNode(DUP));
            body.add(new LdcInsnNode(k));
            body.add(new VarInsnNode(args[k].getOpcode(ILOAD), slot));
            if (args[k].getSort() != Type.LONG) body.add(new InsnNode(I2L));
            body.add(new InsnNode(LASTORE));
            slot += args[k].getSize();
        }
        long salt = rnd.nextLong(), mul = rnd.nextLong() | 1;
        body.add(new LdcInsnNode(seed ^ (salt * mul)));
        body.add(new LdcInsnNode(salt));
        body.add(new LdcInsnNode(mul));
        body.add(new InsnNode(LMUL));
        body.add(new InsnNode(LXOR));
        body.add(new MethodInsnNode(INVOKESTATIC, companion, "invoke", VmProgram.INVOKE_DESC, false));
        Type result = Type.getReturnType(m.desc);
        switch (result.getSort()) {
            case Type.VOID -> { body.add(new InsnNode(POP2)); body.add(new InsnNode(RETURN)); }
            case Type.LONG -> body.add(new InsnNode(LRETURN));
            default -> { body.add(new InsnNode(L2I)); body.add(new InsnNode(IRETURN)); }
        }
        m.instructions = body;
        m.tryCatchBlocks = new ArrayList<>();
        m.localVariables = null;
        m.visibleLocalVariableAnnotations = null;
        m.invisibleLocalVariableAnnotations = null;
        m.maxLocals = slot;
    }

    /** One VM instruction; ref is a LabelNode or MethodNode target, or the label a MARK stands for. */
    private record Insn(int op, long operand, Object ref) {}

    private static final int MARK = -1;
    /** One in this many source instructions is preceded by an opaque-false branch (randomized mode only). */
    private static final int OPAQUE_EVERY = 14;

    /**
     * Encodes methods back to back into a plain stream: canonical opcodes, 4-byte operands, absolute
     * targets. Falling into a jump target goes through a JMP, so every target starts its own key chain.
     * In randomized mode, opaque-false branches lead to dead blocks of decoy instructions and calls.
     */
    private static final class Stream {
        private final String owner;
        private final List<MethodNode> methods;
        private final Random rnd;
        private final List<Insn> insns = new ArrayList<>();
        private final Map<Object, Integer> pcs = new HashMap<>();
        /** One entry per VM stack value: true if the value is exact (sign-extended). */
        private ArrayList<Boolean> exact;
        private Map<LabelNode, Integer> depthAt;
        private boolean reachable;
        private List<LabelNode> deadLabels;
        private MethodNode current;

        Stream(String owner, List<MethodNode> methods, Random rnd) {
            this.owner = owner;
            this.methods = methods;
            this.rnd = rnd;
        }

        int entry(MethodNode m) {
            return pcs.get(m);
        }

        byte[] bytes() {
            for (var m : methods) {
                insns.add(new Insn(MARK, 0, m));
                method(m);
            }
            int pc = 0;
            for (var insn : insns) {
                if (insn.op == MARK) pcs.put(insn.ref, pc);
                else pc += StackVm.size(insn.op);
            }
            var out = new ByteArrayOutputStream();
            for (var insn : insns) {
                if (insn.op == MARK) continue;
                out.write(insn.op);
                long v = insn.operand;
                if (insn.ref != null) v = pcs.get(insn.ref);
                if (insn.op == StackVm.PUSHL) {
                    write4(out, (int) v);
                    write4(out, (int) (v >> 32));
                } else if (StackVm.hasOperand(insn.op)) {
                    write4(out, (int) v);
                }
            }
            return out.toByteArray();
        }

        private static void write4(ByteArrayOutputStream out, int v) {
            for (int i = 0; i < 4; i++) out.write(v >>> (8 * i));
        }

        private void method(MethodNode m) {
            Type[] args = Type.getArgumentTypes(m.desc);
            int argSlots = 0;
            var argIndex = new int[(Type.getArgumentsAndReturnSizes(m.desc) >> 2) - 1];
            for (int k = 0; k < args.length; k++) {
                argIndex[argSlots] = k;
                argSlots += args[k].getSize();
            }
            int n = args.length, slots = argSlots;
            java.util.function.IntUnaryOperator offset = s -> s < slots ? -(n - argIndex[s]) : s - slots;
            current = m;
            int localCount = m.maxLocals - argSlots;
            int operandReserve = Math.min(0xFFFF, m.maxStack + (rnd == null ? 0 : 4));
            int frameSpec = (operandReserve << 16) | localCount;
            if (frameSpec != 0) emit(StackVm.ENTER, frameSpec);

            var jumpTargets = new HashSet<LabelNode>();
            for (var insn : m.instructions) if (insn instanceof JumpInsnNode j) jumpTargets.add(j.label);
            deadLabels = new ArrayList<>();
            exact = new ArrayList<>();
            depthAt = new HashMap<>();
            reachable = true;
            boolean pendingFrame = false;
            for (var insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof LabelNode label) {
                    if (reachable && jumpTargets.contains(label)) jump(StackVm.JMP, label);
                    insns.add(new Insn(MARK, 0, label));
                    Integer depth = depthAt.get(label);
                    pendingFrame = !reachable && depth == null;
                    setDepth(reachable ? exact.size() : depth == null ? 0 : depth);
                    reachable = true;
                    continue;
                }
                if (insn instanceof FrameNode frame) {
                    if (pendingFrame) setDepth(frame.stack == null ? 0 : frame.stack.size());
                    pendingFrame = false;
                    continue;
                }
                if (insn instanceof LineNumberNode) continue;
                if (rnd != null && reachable && rnd.nextInt(OPAQUE_EVERY) == 0) opaqueBranch();
                int op = insn.getOpcode();
                switch (op) {
                    case NOP -> {}
                    case ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5 ->
                            constant(op - ICONST_0);
                    case LCONST_0, LCONST_1 -> constant(op - LCONST_0);
                    case BIPUSH, SIPUSH -> constant(((IntInsnNode) insn).operand);
                    case LDC -> constant(((Number) ((LdcInsnNode) insn).cst).longValue());
                    case ILOAD, LLOAD -> {
                        emitSigned(StackVm.LOAD, offset.applyAsInt(((VarInsnNode) insn).var));
                        exact.add(op == LLOAD);
                    }
                    case ISTORE, LSTORE -> {
                        emitSigned(StackVm.STORE, offset.applyAsInt(((VarInsnNode) insn).var));
                        pop(1);
                    }
                    case IINC -> {
                        var inc = (IincInsnNode) insn;
                        int at = offset.applyAsInt(inc.var);
                        emitSigned(StackVm.LOAD, at);
                        emitSigned(StackVm.PUSH, inc.incr);
                        emit(StackVm.ADD, 0);
                        emitSigned(StackVm.STORE, at);
                    }
                    case POP -> { emit(StackVm.POP, 0); pop(1); }
                    case DUP -> { emit(StackVm.DUP, 0); exact.add(top()); }
                    case IADD, ISUB, IMUL -> binary(vmArith(op), false);
                    case LADD, LSUB, LMUL, LSHL, LSHR, LUSHR -> binary(vmArith(op), true);
                    case ISHL -> binary(StackVm.ISHL, true);
                    case ISHR -> binary(StackVm.ISHR, true);
                    case IUSHR -> binary(StackVm.IUSHR, true);
                    case IAND, IOR, IXOR -> {
                        boolean both = exact.get(exact.size() - 2) && top();
                        binary(vmArith(op), both);
                    }
                    case LAND, LOR, LXOR -> binary(vmArith(op), true);
                    case INEG, LNEG -> {
                        // -x == (x ^ -1) + 1
                        emitSigned(StackVm.PUSH, -1);
                        emit(StackVm.XOR, 0);
                        emitSigned(StackVm.PUSH, 1);
                        emit(StackVm.ADD, 0);
                        exact.set(exact.size() - 1, op == LNEG);
                    }
                    case I2L -> normalize(0);
                    case L2I -> exact.set(exact.size() - 1, false);
                    case I2B -> narrow(56);
                    case I2S -> narrow(48);
                    case I2C -> {
                        emitSigned(StackVm.PUSH, 0xFFFF);
                        emit(StackVm.AND, 0);
                        exact.set(exact.size() - 1, true);
                    }
                    case IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE -> {
                        normalize(0);
                        if (op == IFEQ || op == IFNE) {
                            pop(1);
                            jump(op == IFEQ ? StackVm.JZ : StackVm.JNZ, ((JumpInsnNode) insn).label);
                        } else {
                            constant(0);
                            compare(op - IFEQ, ((JumpInsnNode) insn).label);
                        }
                    }
                    case IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE -> {
                        normalize(1);
                        normalize(0);
                        compare(op - IF_ICMPEQ, ((JumpInsnNode) insn).label);
                    }
                    case LCMP -> {
                        var branch = (JumpInsnNode) real(insn.getNext());
                        compare(branch.getOpcode() - IFEQ, branch.label);
                        insn = branch;
                    }
                    case GOTO -> {
                        jump(StackVm.JMP, ((JumpInsnNode) insn).label);
                        reachable = false;
                    }
                    case IRETURN, LRETURN, RETURN -> {
                        if (op == RETURN) constant(0);
                        emit(StackVm.RET, n);
                        exact.clear();
                        reachable = false;
                    }
                    case INVOKESTATIC -> {
                        var call = (MethodInsnNode) insn;
                        MethodNode target = find(methods, call);
                        if (target == null || (owner != null && !call.owner.equals(owner))) {
                            throw new IllegalArgumentException("Call outside the lowered set: "
                                    + call.owner + '.' + call.name + call.desc);
                        }
                        insns.add(new Insn(StackVm.CALL, 0, target));
                        pop(Type.getArgumentTypes(call.desc).length);
                        Type result = Type.getReturnType(call.desc);
                        if (result.getSort() == Type.VOID) emit(StackVm.POP, 0);
                        else exact.add(result.getSort() == Type.LONG);
                    }
                    default -> throw new IllegalArgumentException("Unsupported opcode " + op);
                }
            }
            for (var dead : deadLabels) deadBlock(dead, n);
        }

        /**
         * Net-zero stack effect. Jumps to a dead block under a condition that is false for every
         * 64-bit value: x(x+1) is even, and squares mod 8 are 0, 1 or 4.
         */
        private void opaqueBranch() {
            if (exact.isEmpty()) {
                emit(StackVm.PUSH, rnd.nextInt());
                emit(StackVm.DUP, 0);
            } else {
                emit(StackVm.DUP, 0);
            }
            emit(StackVm.DUP, 0);
            if (rnd.nextBoolean()) {
                emit(StackVm.PUSH, 1);
                emit(StackVm.ADD, 0);
                emit(StackVm.MUL, 0);
                emit(StackVm.PUSH, 1);
                emit(StackVm.AND, 0);
            } else {
                emit(StackVm.MUL, 0);
                emit(StackVm.PUSH, 7);
                emit(StackVm.AND, 0);
                emit(StackVm.PUSH, new int[]{2, 3, 5, 6, 7}[rnd.nextInt(5)]);
                emit(StackVm.EQ, 0);
            }
            LabelNode dead;
            if (deadLabels.isEmpty() || rnd.nextInt(3) == 0) {
                dead = new LabelNode();
                deadLabels.add(dead);
            } else {
                dead = deadLabels.get(rnd.nextInt(deadLabels.size()));
            }
            emit(StackVm.JNZ, 0, dead);
            if (exact.isEmpty()) emit(StackVm.POP, 0);
        }

        /** Never executed: decoy instructions, a call into a real lowered method, and a return. */
        private void deadBlock(LabelNode label, int argCount) {
            insns.add(new Insn(MARK, 0, label));
            int count = 2 + rnd.nextInt(4);
            for (int i = 0; i < count; i++) {
                emit(StackVm.DECOY0 + rnd.nextInt(StackVm.PLAIN_DECOYS), rnd.nextInt());
                if (i == count / 2) {
                    var target = methods.get(rnd.nextInt(methods.size()));
                    for (int k = Type.getArgumentTypes(target.desc).length; k > 0; k--) {
                        if (rnd.nextBoolean()) emit(StackVm.PUSH, rnd.nextInt(64) - 8);
                        else emit(StackVm.LOAD, rnd.nextInt(Math.max(1, argCount)) - argCount);
                    }
                    insns.add(new Insn(StackVm.CALL, 0, target));
                    emit(StackVm.POP, 0);
                }
            }
            emit(StackVm.PUSH, 0);
            emit(StackVm.RET, argCount);
        }

        private static int vmArith(int op) {
            return switch (op) {
                case IADD, LADD -> StackVm.ADD;
                case ISUB, LSUB -> StackVm.SUB;
                case IMUL, LMUL -> StackVm.MUL;
                case IAND, LAND -> StackVm.AND;
                case IOR, LOR -> StackVm.OR;
                case IXOR, LXOR -> StackVm.XOR;
                case LSHL -> StackVm.SHL;
                case LSHR -> StackVm.SHR;
                case LUSHR -> StackVm.USHR;
                default -> throw new IllegalArgumentException("Not arithmetic: " + op);
            };
        }

        /** relation: 0 EQ, 1 NE, 2 LT, 3 GE, 4 GT, 5 LE, as in the JVM IF opcode order. */
        private void compare(int relation, LabelNode target) {
            int vmOp = switch (relation) {
                case 0, 1 -> StackVm.EQ;
                case 2, 3 -> StackVm.LT;
                default -> StackVm.GT;
            };
            emit(vmOp, 0);
            pop(2);
            jump(relation % 2 == 0 ? StackVm.JNZ : StackVm.JZ, target);
        }

        private void binary(int vmOp, boolean resultExact) {
            emit(vmOp, 0);
            pop(2);
            exact.add(resultExact);
        }

        private void narrow(int shift) {
            emitSigned(StackVm.PUSH, shift);
            emit(StackVm.SHL, 0);
            emitSigned(StackVm.PUSH, shift);
            emit(StackVm.SHR, 0);
            exact.set(exact.size() - 1, true);
        }

        private void constant(long value) {
            emitSigned(StackVm.PUSH, value);
            exact.add(true);
        }

        private void normalize(int fromTop) {
            int i = exact.size() - 1 - fromTop;
            if (exact.get(i)) return;
            emit(StackVm.SEXT, fromTop);
            exact.set(i, true);
        }

        private void jump(int vmOp, LabelNode target) {
            depthAt.putIfAbsent(target, exact.size());
            emit(vmOp, 0, target);
        }

        /** Values reaching a label may come from other edges, so none is known exact. */
        private void setDepth(int depth) {
            exact.clear();
            for (int i = 0; i < depth; i++) exact.add(false);
        }

        private boolean top() {
            return exact.get(exact.size() - 1);
        }

        private void pop(int count) {
            for (int i = 0; i < count; i++) exact.remove(exact.size() - 1);
        }

        private void emitSigned(int op, long value) {
            emit(op, value);
        }

        private void emit(int op, long operand) {
            emit(op, operand, null);
        }

        private void emit(int op, long operand, Object ref) {
            if (op == StackVm.PUSH && operand != (int) operand) op = StackVm.PUSHL;
            insns.add(new Insn(op, operand, ref));
        }
    }
}
