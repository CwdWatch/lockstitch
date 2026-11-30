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

    private static final String VM = "lockstitch/StackVm";

    /** {@code lowered} holds {@link #key} ids of every rewritten method. */
    record Result(Map<String, byte[]> classes, Set<String> lowered) {}

    static String key(String owner, MethodNode m) {
        return owner + '.' + m.name + m.desc;
    }

    static Result transform(Map<String, byte[]> classes) {
        var output = new LinkedHashMap<String, byte[]>();
        var lowered = new HashSet<String>();
        classes.forEach((name, bytes) -> {
            var owner = new ClassNode();
            new ClassReader(bytes).accept(owner, ClassReader.EXPAND_FRAMES);
            List<MethodNode> selected = select(owner);
            if (selected.isEmpty()) {
                output.put(name, bytes);
                return;
            }
            var stream = new Stream(owner.name, selected);
            String code = stream.encode();
            for (var m : selected) {
                stub(m, code, stream.entry(m));
                lowered.add(key(owner.name, m));
            }
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            owner.accept(writer);
            output.put(name, writer.toByteArray());
        });
        return new Result(output, lowered);
    }

    /** Lowers one method whose calls, if any, are to itself. Its entry is offset 0. */
    static byte[] lower(MethodNode method) {
        return new Stream(null, List.of(method)).bytes();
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
        var selected = new LinkedHashSet<MethodNode>();
        for (var m : owner.methods) if (eligible(m)) selected.add(m);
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

    private static void stub(MethodNode m, String code, int entry) {
        Type[] args = Type.getArgumentTypes(m.desc);
        var body = new InsnList();
        body.add(new LdcInsnNode(code));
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
        body.add(new MethodInsnNode(INVOKESTATIC, VM, "exec", "(Ljava/lang/String;I[J)J", false));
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

    /**
     * Encodes methods back to back. Branch and call operands are varints whose width
     * depends on the targets, so encoding repeats until every label and entry offset is
     * stable. Offsets only grow between rounds, so this terminates.
     */
    private static final class Stream {
        private final String owner;
        private final List<MethodNode> methods;
        private Map<Object, Integer> pcs = new HashMap<>();
        private Map<Object, Integer> next;
        private ByteArrayOutputStream out;
        /** One entry per VM stack value: true if the value is exact (sign-extended). */
        private ArrayList<Boolean> exact;
        private Map<LabelNode, Integer> depthAt;
        private boolean reachable;

        Stream(String owner, List<MethodNode> methods) {
            this.owner = owner;
            this.methods = methods;
        }

        int entry(MethodNode m) {
            return pcs.get(m);
        }

        String encode() {
            byte[] code = bytes();
            int utf = 0;
            for (byte b : code) utf += b > 0 ? 1 : 2;
            if (utf > 65535) throw new IllegalArgumentException("Lowered stream too large for " + owner);
            var chars = new char[code.length];
            for (int i = 0; i < code.length; i++) chars[i] = (char) (code[i] & 0xFF);
            return new String(chars);
        }

        byte[] bytes() {
            while (true) {
                out = new ByteArrayOutputStream();
                next = new HashMap<>();
                for (var m : methods) {
                    next.put(m, out.size());
                    method(m);
                }
                if (next.equals(pcs)) return out.toByteArray();
                pcs = next;
            }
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
            if (m.maxLocals > argSlots) emit(StackVm.ENTER, m.maxLocals - argSlots);

            exact = new ArrayList<>();
            depthAt = new HashMap<>();
            reachable = true;
            boolean pendingFrame = false;
            for (var insn = m.instructions.getFirst(); insn != null; insn = insn.getNext()) {
                if (insn instanceof LabelNode label) {
                    next.put(label, out.size());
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
                        emit(StackVm.CALL, pcs.getOrDefault(target, 0));
                        pop(Type.getArgumentTypes(call.desc).length);
                        Type result = Type.getReturnType(call.desc);
                        if (result.getSort() == Type.VOID) emit(StackVm.POP, 0);
                        else exact.add(result.getSort() == Type.LONG);
                    }
                    default -> throw new IllegalArgumentException("Unsupported opcode " + op);
                }
            }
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
            emit(vmOp, pcs.getOrDefault(target, 0));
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
            emit(op, (value << 1) ^ (value >> 63));
        }

        private void emit(int op, long operand) {
            out.write(op);
            do {
                int b = (int) (operand & 0x7F);
                operand >>>= 7;
                out.write(operand != 0 ? b | 0x80 : b);
            } while (operand != 0);
        }
    }
}
