package lockstitch;

import static org.objectweb.asm.Opcodes.*;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import lockstitch.fixtures.*;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/**
 * Tries every order of the protection passes over the fixtures and ranks them.
 * Run with {@code ./gradlew passOrder}; writes build/pass-order.md.
 *
 * An order is valid only if every fixture method behaves identically. Valid orders are
 * ranked by: passes that still changed the code in their position (more is better),
 * then original constants an attacker can still read (bytecode literals plus PUSH
 * operands decoded from StackVm streams; fewer is better), then size growth.
 */
public final class PassOrderSearch {
    private PassOrderSearch() {}

    record State(Map<String, byte[]> classes, Set<String> lowered) {}

    interface Pass { State apply(State s, int seed); }

    static final Map<String, Pass> PASSES = new LinkedHashMap<>();
    static {
        PASSES.put("Lowering", (s, seed) -> {
            var r = Lowering.transform(s.classes());
            var lowered = new HashSet<>(s.lowered());
            lowered.addAll(r.lowered());
            return new State(r.classes(), lowered);
        });
        PASSES.put("KeyThreading", (s, seed) -> new State(KeyThreading.transform(s.classes(), seed, s.lowered(), true), s.lowered()));
        PASSES.put("Mba", (s, seed) -> new State(Mba.transform(s.classes(), seed), s.lowered()));
        PASSES.put("ConstantScramble", (s, seed) -> new State(ConstantScramble.transform(s.classes(), seed), s.lowered()));
        PASSES.put("BitSerial", (s, seed) -> new State(BitSerial.transform(s.classes(), seed), s.lowered()));
    }

    static final List<Class<?>> FIXTURES = List.of(VmMath.class, FlowMix.class, BitMath.class, BitWide.class,
            KeySteps.class, KeyEntry.class, KeyBox.class, Adjustment.class);
    static final int[] INTS = {0, 1, -1, 7, 31, 255, -128, 40000, Integer.MAX_VALUE, Integer.MIN_VALUE, 0x12345678};

    static final int LIMIT = 300;

    record Outcome(List<String> order, String error, int effective, int exposed, double growth, double nanosPerCall) {}

    public static void main(String[] args) throws Exception {
        int seed = args.length > 0 ? Integer.parseInt(args[0]) : 12345;
        var input = new LinkedHashMap<String, byte[]>();
        for (var c : FIXTURES) input.put(Type.getInternalName(c), BehaviorSupport.bytes(c));
        int inputSize = input.values().stream().mapToInt(b -> b.length).sum();
        var secrets = constants(input);
        var expected = run(input);

        // Orders run in parallel; one that has not finished in LIMIT seconds is reported as a timeout.
        var pool = java.util.concurrent.Executors.newFixedThreadPool(
                Runtime.getRuntime().availableProcessors(), r -> {
                    var t = new Thread(r);
                    t.setDaemon(true);
                    return t;
                });
        var orders = args.length > 1 ? List.of(Arrays.asList(args[1].split(",")))
                : permutations(new ArrayList<>(PASSES.keySet()));
        var futures = new ArrayList<java.util.concurrent.Future<Outcome>>();
        for (var order : orders) futures.add(pool.submit(() -> evaluate(order, input, inputSize, secrets, expected, seed)));
        var outcomes = new ArrayList<Outcome>();
        long deadline = System.nanoTime() + LIMIT * 1_000_000_000L;
        for (int i = 0; i < orders.size(); i++) {
            try {
                outcomes.add(futures.get(i).get(Math.max(1, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS));
            } catch (java.util.concurrent.TimeoutException e) {
                outcomes.add(new Outcome(orders.get(i), "timeout", 0, -1, 0, 0));
            }
        }
        outcomes.sort(Comparator.comparing((Outcome o) -> o.error() != null)
                .thenComparing(o -> -o.effective())
                .thenComparingInt(Outcome::exposed)
                .thenComparingDouble(Outcome::growth));
        var report = new StringBuilder("# Pass order search (seed " + seed + ")\n\n");
        report.append("Original secret constants: ").append(secrets.size()).append(", baseline ")
                .append(String.format("%.0f ns/call", expected.nanos())).append("\n\n");
        report.append("| rank | order | effective | exposed | growth | ns/call | error |\n|---|---|---|---|---|---|---|\n");
        int rank = 1;
        for (var o : outcomes) {
            report.append(String.format("| %d | %s | %d | %d | %.1fx | %.0f | %s |%n", rank++,
                    String.join(" > ", o.order()), o.effective(), o.exposed(), o.growth(), o.nanosPerCall(),
                    o.error() == null ? "" : o.error().replace('|', '/')));
        }
        Path out = Path.of("build/pass-order.md");
        Files.writeString(out, report);
        System.out.println(report.substring(0, Math.min(report.length(), 4000)));
    }

    static Outcome evaluate(List<String> order, Map<String, byte[]> input, int inputSize,
            Set<Long> secrets, Run expected, int seed) {
        var state = new State(input, Set.of());
        int effective = 0;
        try {
            for (var name : order) {
                var next = PASSES.get(name).apply(state, seed);
                if (!sameBytes(state.classes(), next.classes())) effective++;
                state = next;
            }
            var withRuntime = new HashMap<>(state.classes());
            var actual = run(withRuntime);
            String diff = expected.diff(actual);
            int size = state.classes().values().stream().mapToInt(b -> b.length).sum();
            int exposed = exposed(state.classes(), secrets);
            return new Outcome(order, diff, effective, exposed, size / (double) inputSize, actual.nanos());
        } catch (Throwable e) {
            return new Outcome(order, e.getClass().getSimpleName() + ": " + e.getMessage(), effective, -1, 0, 0);
        }
    }

    private static boolean sameBytes(Map<String, byte[]> a, Map<String, byte[]> b) {
        if (!a.keySet().equals(b.keySet())) return false;
        for (var k : a.keySet()) if (!Arrays.equals(a.get(k), b.get(k))) return false;
        return true;
    }

    /** Integral constants of the input that are not trivial small values. */
    static Set<Long> constants(Map<String, byte[]> classes) {
        var all = new HashSet<Long>();
        literals(classes, all::add);
        all.removeIf(v -> v >= -1 && v <= 8);
        return all;
    }

    static int exposed(Map<String, byte[]> classes, Set<Long> secrets) {
        var seen = new HashSet<Long>();
        literals(classes, seen::add);
        seen.retainAll(secrets);
        return seen.size();
    }

    interface Sink { void add(long v); }

    private static void literals(Map<String, byte[]> classes, Sink sink) {
        for (byte[] bytes : classes.values()) {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node, 0);
            for (var m : node.methods) {
                for (var insn : m.instructions) {
                    int op = insn.getOpcode();
                    if (op >= ICONST_M1 && op <= ICONST_5) sink.add(op - ICONST_0);
                    else if (op == BIPUSH || op == SIPUSH) sink.add(((IntInsnNode) insn).operand);
                    else if (insn instanceof LdcInsnNode ldc) {
                        if (ldc.cst instanceof Number n && !(ldc.cst instanceof Float || ldc.cst instanceof Double)) {
                            sink.add(n.longValue());
                            if (ldc.cst instanceof Integer i) sink.add(i & 0xFFFFFFFFL);
                        } else if (ldc.cst instanceof String s && isVmStream(insn)) {
                            vmPushes(s.getBytes(StandardCharsets.ISO_8859_1), sink);
                        }
                    }
                }
            }
        }
    }

    private static boolean isVmStream(AbstractInsnNode insn) {
        for (var i = insn.getNext(); i != null; i = i.getNext()) {
            if (i instanceof MethodInsnNode call) return call.owner.equals("lockstitch/StackVm");
        }
        return false;
    }

    /** What an attacker who knows the VM format reads straight out of a stream. */
    private static void vmPushes(byte[] code, Sink sink) {
        int pc = 0;
        while (pc < code.length) {
            int op = code[pc++] & 0xFF;
            long v = 0;
            int shift = 0;
            byte b;
            do {
                b = code[pc++];
                v |= (long) (b & 0x7F) << shift;
                shift += 7;
            } while (b < 0);
            if (op == StackVm.PUSH) {
                long value = (v >>> 1) ^ -(v & 1);
                sink.add(value);
                sink.add(value & 0xFFFFFFFFL);
                sink.add((int) value);
            }
        }
    }

    record Run(Map<String, String> results, double nanos) {
        String diff(Run other) {
            for (var e : results.entrySet()) {
                String got = other.results().get(e.getKey());
                if (!e.getValue().equals(got)) return "mismatch " + e.getKey() + ": " + e.getValue() + " vs " + got;
            }
            return null;
        }
    }

    /** Calls each public static int/long method of every fixture over edge inputs. */
    static Run run(Map<String, byte[]> classes) throws Exception {
        var withVm = new HashMap<>(classes);
        withVm.put("lockstitch/StackVm", BehaviorSupport.bytes(StackVm.class));
        var results = new TreeMap<String, String>();
        long calls = 0, start = System.nanoTime();
        for (var fixture : FIXTURES) {
            Class<?> c = BehaviorSupport.define(withVm, fixture);
            for (Method m : c.getDeclaredMethods()) {
                if (!Modifier.isStatic(m.getModifiers()) || !Modifier.isPublic(m.getModifiers())) continue;
                if (!Arrays.stream(m.getParameterTypes()).allMatch(t -> t == int.class || t == long.class)) continue;
                var params = m.getParameterTypes();
                int combos = (int) Math.pow(INTS.length, params.length);
                for (int k = 0; k < Math.min(combos, 400); k++) {
                    Object[] a = new Object[params.length];
                    int rest = k * 7919 % combos;
                    for (int p = 0; p < params.length; p++) {
                        int i = INTS[rest % INTS.length];
                        rest /= INTS.length;
                        a[p] = params[p] == long.class ? (Object) (((long) i << 21) ^ (i * 0x9E3779B97F4A7C15L)) : (Object) i;
                    }
                    if (m.getName().equals("fact")) a[0] = (int) a[0] & 15;
                    if (m.getName().equals("sumSquares")) a[0] = (int) a[0] & 1023;
                    if (m.getName().equals("loop") && params[0] == int.class) a[0] = (int) a[0] & 63;
                    if (m.getName().equals("step")) continue;
                    results.put(fixture.getSimpleName() + "." + m.getName() + Arrays.toString(a), call(m, a));
                    calls++;
                }
            }
        }
        return new Run(results, (System.nanoTime() - start) / (double) calls);
    }

    private static String call(Method m, Object[] a) {
        try {
            m.setAccessible(true);
            return String.valueOf(m.invoke(null, a));
        } catch (InvocationTargetException e) {
            return "throws " + e.getCause().getClass().getName();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static List<List<String>> permutations(List<String> items) {
        if (items.isEmpty()) return List.of(List.of());
        var out = new ArrayList<List<String>>();
        for (var first : items) {
            var rest = new ArrayList<>(items);
            rest.remove(first);
            for (var tail : permutations(rest)) {
                var p = new ArrayList<String>();
                p.add(first);
                p.addAll(tail);
                out.add(p);
            }
        }
        return out;
    }
}
