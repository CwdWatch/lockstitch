package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.*;

/** Per-build VM parameters, stream encryption and generation of the interpreter class. */
final class VmRuntime {
    private VmRuntime() {}

    /**
     * perm maps an opcode to its byte; copies[k] are the bytes of decoy shape k (the first is the
     * canonical one); spare bytes become extra copies of call-shaped decoys.
     */
    record Params(int[] perm, int[][] copies, int[] spare, long g, long m1, long m2, String name, String exec) {
        long at(long seed, int pc) {
            return StackVm.at(seed, pc, g, m1, m2);
        }

        long step(long rk, int p, long v) {
            return StackVm.step(rk, p, v, g, m1, m2);
        }
    }

    /** Called by decoy handlers; static, public, integral. */
    record Target(String owner, String name, String desc) {}

    static final Params TEMPLATE;
    static {
        int[] perm = new int[StackVm.OPS];
        int[][] copies = new int[StackVm.PLAIN_DECOYS][];
        for (int i = 0; i < perm.length; i++) perm[i] = i;
        for (int k = 0; k < copies.length; k++) copies[k] = new int[]{StackVm.DECOY0 + k};
        TEMPLATE = new Params(perm, copies, new int[0], StackVm.G, StackVm.M1, StackVm.M2,
                "lockstitch/StackVm", "exec");
    }

    static Params params(Random r) {
        String template = TEMPLATE.name();
        return params(r, template.substring(0, template.lastIndexOf('/')), new HashSet<>());
    }

    static Params params(Random r, String packageName, Set<String> usedNames) {
        var bytes = new ArrayList<Integer>();
        for (int i = 0; i < 256; i++) bytes.add(i);
        java.util.Collections.shuffle(bytes, r);
        int[] perm = new int[StackVm.OPS];
        for (int i = 0; i < perm.length; i++) perm[i] = bytes.get(i);
        int next = perm.length;
        int extra = 20 + r.nextInt(25), plain = extra * 2 / 3;
        var lists = new ArrayList<List<Integer>>();
        for (int k = 0; k < StackVm.PLAIN_DECOYS; k++) lists.add(new ArrayList<>(List.of(perm[StackVm.DECOY0 + k])));
        for (int i = 0; i < plain; i++) lists.get(r.nextInt(lists.size())).add(bytes.get(next++));
        int[] spare = new int[extra - plain];
        for (int i = 0; i < spare.length; i++) spare[i] = bytes.get(next++);
        int[][] copies = new int[lists.size()][];
        for (int k = 0; k < copies.length; k++) copies[k] = lists.get(k).stream().mapToInt(Integer::intValue).toArray();
        return new Params(perm, copies, spare, r.nextLong() | 1, r.nextLong() | 1, r.nextLong() | 1,
                uniqueName(r, packageName, "", 6, usedNames), word(r, 3));
    }

    /** Allocates a deterministic internal class name and reserves it in usedNames. */
    static String uniqueName(Random r, String packageName, String prefix, int letters, Set<String> usedNames) {
        String name;
        do {
            String simple = prefix + word(r, letters);
            name = packageName.isEmpty() ? simple : packageName + "/" + simple;
        } while (!usedNames.add(name));
        return name;
    }

    private static String word(Random r, int n) {
        var sb = new StringBuilder();
        sb.append((char) ('A' + r.nextInt(26)));
        for (int i = 1; i < n; i++) sb.append((char) ('a' + r.nextInt(26)));
        return sb.toString();
    }

    /** Value the stub must pass for a method entry. */
    static int entry(int pc, long seed) {
        return pc ^ (int) (seed >>> 32);
    }

    /**
     * Encrypts a plain stream (canonical opcodes, plain operands). Method entries, jump and call
     * targets start a fresh key chain; everything else continues the chain.
     */
    static byte[] encrypt(byte[] plain, Set<Integer> entries, Params p, long seed, Random r) {
        var starts = new HashSet<>(entries);
        for (int pc = 0; pc < plain.length; ) {
            int op = plain[pc] & 0xFF;
            if (op == StackVm.JMP || op == StackVm.JZ || op == StackVm.JNZ || op == StackVm.CALL) starts.add(i4(plain, pc + 1));
            pc += StackVm.size(op);
        }
        byte[] out = new byte[plain.length];
        long rk = 0;
        for (int pc = 0; pc < plain.length; ) {
            int op = plain[pc] & 0xFF;
            if (starts.contains(pc)) rk = p.at(seed, pc);
            int b;
            if (op >= StackVm.DECOY0) {
                int[] c = p.copies()[op - StackVm.DECOY0];
                b = c[r.nextInt(c.length)];
            } else {
                b = p.perm()[op];
            }
            out[pc] = (byte) (b ^ (int) rk);
            long v = 0;
            if (op == StackVm.PUSHL) {
                long w = (long) i4(plain, pc + 5) << 32 | (i4(plain, pc + 1) & 0xFFFFFFFFL);
                put(out, pc + 1, i4(plain, pc + 1) ^ (int) (rk >>> 32));
                put(out, pc + 5, i4(plain, pc + 5) ^ (int) (rk >>> 16));
                v = w;
            } else if (StackVm.hasOperand(op)) {
                v = i4(plain, pc + 1);
                put(out, pc + 1, i4(plain, pc + 1) ^ (int) (rk >>> 32));
            }
            if (op != StackVm.JMP && op != StackVm.RET) rk = p.step(rk, b, v);
            pc += StackVm.size(op);
        }
        return out;
    }

    private static int i4(byte[] c, int p) {
        return StackVm.i4(c, p);
    }

    private static void put(byte[] c, int p, int v) {
        for (int i = 0; i < 4; i++) c[p + i] = (byte) (v >>> (8 * i));
    }

    // ---- generation of the interpreter class ----

    private static final String TEMPLATE_NAME = "lockstitch/StackVm";

    static byte[] generate(Params p, List<Target> targets, Random r) {
        var cn = new ClassNode();
        try (var in = StackVm.class.getResourceAsStream("StackVm.class")) {
            new ClassReader(in).accept(cn, ClassReader.SKIP_DEBUG | ClassReader.EXPAND_FRAMES);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        for (var m : cn.methods) {
            for (var insn : m.instructions) {
                if (insn instanceof LdcInsnNode ldc && ldc.cst instanceof Long l) {
                    if (l == StackVm.G) ldc.cst = p.g();
                    else if (l == StackVm.M1) ldc.cst = p.m1();
                    else if (l == StackVm.M2) ldc.cst = p.m2();
                }
            }
        }
        MethodNode exec = cn.methods.stream().filter(m -> m.name.equals("exec")).findFirst().orElseThrow();
        remapSwitch(exec, p, r);
        for (var m : cn.methods) retarget(cn, m, targets, r);
        keepReachable(cn);
        rename(cn, p, r);
        cn.fields.clear();
        cn.access = ACC_PUBLIC | ACC_FINAL | ACC_SUPER;
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cn.accept(writer);
        return writer.toByteArray();
    }

    private static void remapSwitch(MethodNode exec, Params p, Random r) {
        TableSwitchInsnNode sw = null;
        for (var insn : exec.instructions) if (insn instanceof TableSwitchInsnNode t) sw = t;
        var cases = new TreeMap<Integer, LabelNode>();
        for (int i = 0; i < sw.labels.size(); i++) cases.put(sw.min + i, sw.labels.get(i));
        var targets = new HashSet<>(sw.labels);
        targets.add(sw.dflt);
        var order = new ArrayList<AbstractInsnNode>();
        for (var insn : exec.instructions) order.add(insn);

        var keys = new TreeMap<Integer, LabelNode>();
        cases.forEach((op, label) -> keys.put(p.perm()[op], label));
        var identity = new HashMap<LabelNode, LabelNode>();
        for (var insn : order) if (insn instanceof LabelNode l) identity.put(l, l);

        var clones = new InsnList();
        var spare = new ArrayList<Integer>();
        for (int b : p.spare()) spare.add(b);
        var jobs = new ArrayList<int[]>(); // {shape, byte}
        for (int k = 0; k < p.copies().length; k++) {
            for (int j = 1; j < p.copies()[k].length; j++) jobs.add(new int[]{k, p.copies()[k][j]});
        }
        for (int b : spare) jobs.add(new int[]{StackVm.PLAIN_DECOYS + r.nextInt(StackVm.DECOYS - StackVm.PLAIN_DECOYS), b});
        for (var job : jobs) {
            LabelNode start = cases.get(StackVm.DECOY0 + job[0]);
            int from = order.indexOf(start), to = order.size();
            for (int i = from + 1; i < order.size(); i++) {
                if (order.get(i) instanceof LabelNode l && targets.contains(l)) { to = i; break; }
            }
            var map = new HashMap<>(identity);
            for (int i = from; i < to; i++) if (order.get(i) instanceof LabelNode l) map.put(l, new LabelNode());
            for (int i = from; i < to; i++) {
                clones.add(mutate(order.get(i).clone(map), r));
            }
            keys.put(job[1], map.get(start));
        }
        exec.instructions.add(clones);
        var table = new LookupSwitchInsnNode(sw.dflt, keys.keySet().stream().mapToInt(Integer::intValue).toArray(),
                keys.values().toArray(new LabelNode[0]));
        exec.instructions.set(sw, table);
    }

    /** Decoy bodies never run, so any same-typed operator is fine. */
    private static AbstractInsnNode mutate(AbstractInsnNode insn, Random r) {
        int[][] groups = {{LADD, LSUB, LXOR, LOR, LAND}, {IADD, ISUB, IXOR, IOR, IAND}};
        for (int[] g : groups) {
            for (int op : g) {
                if (insn.getOpcode() == op && r.nextInt(3) == 0) return new InsnNode(g[r.nextInt(g.length)]);
            }
        }
        return insn;
    }

    private static void retarget(ClassNode cn, MethodNode m, List<Target> targets, Random r) {
        for (var insn : m.instructions) {
            if (!(insn instanceof MethodInsnNode call) || !call.owner.equals(cn.name)) continue;
            switch (call.name) {
                case "X" -> call.name = "x" + r.nextInt(4);
                case "XL" -> call.name = "l" + r.nextInt(4);
                case "T" -> call.name = "t" + r.nextInt(8);
                case "cI", "cII", "cJ", "cJJ" -> {
                    var fit = targets.stream().filter(t -> t.desc().equals(call.desc)).toList();
                    if (!fit.isEmpty()) {
                        var t = fit.get(r.nextInt(fit.size()));
                        call.owner = t.owner();
                        call.name = t.name();
                    }
                }
                default -> {}
            }
        }
    }

    private static void keepReachable(ClassNode cn) {
        var keep = new HashSet<String>();
        var work = new ArrayList<MethodNode>();
        work.add(cn.methods.stream().filter(m -> m.name.equals("exec")).findFirst().orElseThrow());
        while (!work.isEmpty()) {
            var m = work.remove(work.size() - 1);
            if (!keep.add(m.name + m.desc)) continue;
            for (var insn : m.instructions) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(cn.name)) {
                    for (var n : cn.methods) if (n.name.equals(call.name) && n.desc.equals(call.desc)) work.add(n);
                }
            }
        }
        cn.methods.removeIf(m -> !keep.contains(m.name + m.desc));
    }

    private static void rename(ClassNode cn, Params p, Random r) {
        var names = new HashMap<String, String>();
        var used = new HashSet<String>();
        for (var m : cn.methods) {
            String name;
            if (m.name.equals("exec")) {
                name = p.exec();
            } else {
                do name = word(r, 2).toLowerCase(); while (!used.add(name) || name.equals(p.exec()));
            }
            names.put(m.name + m.desc, name);
        }
        for (var m : cn.methods) {
            for (var insn : m.instructions) {
                if (insn instanceof MethodInsnNode call && call.owner.equals(cn.name)) {
                    call.name = names.get(call.name + call.desc);
                    call.owner = p.name();
                }
            }
        }
        for (var m : cn.methods) m.name = names.get(m.name + m.desc);
        cn.name = p.name();
    }
}
