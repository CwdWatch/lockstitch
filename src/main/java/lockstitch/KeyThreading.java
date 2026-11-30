package lockstitch;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

/** Threads explicit keys between statically bound methods of the supplied classes. */
public final class KeyThreading {
    private KeyThreading() {}

    private record Id(String owner, String name, String descriptor) {}

    /** Both maps use JVM internal names (e.g. sample/Main), without a .class suffix. */
    public static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed) {
        return transform(classes, seed, Set.of());
    }

    /** Methods named in {@code lowered} (see {@link Lowering#key}) are VM stubs: their literals get the strongest decoders. */
    static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed, Set<String> lowered) {
        return transform(classes, seed, lowered, false);
    }

    /** With {@code mba}, int and long add, sub, xor, and, or in keyed bodies also become MBA expressions. */
    static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed, Set<String> lowered, boolean mba) {
        return transform(classes, seed, lowered, mba, Selection.ALL);
    }

    /** Methods the selection does not allow keep their body and are never keyed, so callers use their original ABI. */
    static Map<String, byte[]> transform(Map<String, byte[]> classes, int seed, Set<String> lowered, boolean mba,
            Selection selection) {
        var owners = new TreeMap<String, ClassNode>();
        Set<String> takenNames = new HashSet<>();
        classes.forEach((name, bytes) -> {
            var owner = new ClassNode();
            new ClassReader(bytes).accept(owner, ClassReader.EXPAND_FRAMES);
            if (!owner.name.equals(name)) {
                throw new IllegalArgumentException("Expected " + name + " but class declares " + owner.name);
            }
            owners.put(name, owner);
            owner.methods.forEach(m -> takenNames.add(m.name));
        });

        // Plan on the original declarations and instructions. In particular, back edges
        // and recursive calls must not depend on which body has already been rewritten.
        var methods = new LinkedHashMap<Id, KeyMethod>();
        int nextName = 0;
        for (var owner : owners.values()) {
            Set<String> constructors = new HashSet<>();
            for (var m : owner.methods) if (m.name.equals("<init>")) constructors.add(m.desc);
            for (var method : owner.methods) {
                String keyedName = null;
                if (KeyMethod.supportsExtraArgument(method) && selection.allows(owner.name, method, Pass.KEYS)) {
                    if (method.name.equals("<init>")) {
                        if (!constructors.contains(KeyMethod.appendKey(method.desc))) keyedName = "<init>";
                    } else {
                        do { keyedName = "$lockstitch$" + nextName++; } while (!takenNames.add(keyedName));
                    }
                }
                methods.put(new Id(owner.name, method.name, method.desc), new KeyMethod(owner, method, keyedName));
            }
        }
        for (var caller : methods.values()) {
            for (var insn : caller.original.instructions) {
                if (insn instanceof MethodInsnNode call) {
                    var target = directTarget(caller.owner, call, owners, methods);
                    if (target != null) caller.connect(call, target);
                }
            }
        }

        var output = new LinkedHashMap<String, byte[]>();
        for (var owner : owners.values()) {
            if (owner.methods.stream().noneMatch(KeyMethod::hasCode)) {
                output.put(owner.name, classes.get(owner.name));
                continue;
            }
            rejectOpaqueAttributes(owner);
            // New synthetic implementations are appended to owner.methods during rewriting.
            int originalCount = owner.methods.size();
            for (int i = 0; i < originalCount; i++) {
                var m = owner.methods.get(i);
                if (KeyMethod.hasCode(m) && selection.allows(owner.name, m, Pass.KEYS)) methods.get(new Id(owner.name, m.name, m.desc)).rewrite(seed, mba, lowered.contains(Lowering.key(owner.name, m)));
            }
            if (owner.methods.size() > 65535) throw new IllegalArgumentException("Too many methods in " + owner.name);
            // KeyBody extends the verified input frames. Never load application classes
            // into Lockstitch's class loader to guess a common superclass.
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            owner.accept(writer);
            output.put(owner.name, writer.toByteArray());
        }
        return output;
    }

    private static KeyMethod directTarget(ClassNode caller, MethodInsnNode call,
            Map<String, ClassNode> owners, Map<Id, KeyMethod> methods) {
        ClassNode symbolic = owners.get(call.owner);
        if (symbolic == null) return null;
        KeyMethod target = null;
        int depth = 0;
        for (ClassNode c = symbolic; c != null; c = c.superName == null ? null : owners.get(c.superName)) {
            if (++depth > owners.size()) throw new IllegalArgumentException("Cyclic superclass chain: " + call.owner);
            target = methods.get(new Id(c.name, call.name, call.desc));
            // A declaration, even an abstract or native one, ends the class lookup.
            if (target != null || call.name.equals("<init>") || (c.access & Opcodes.ACC_INTERFACE) != 0) break;
        }
        if (target == null || target.keyedName == null) return null;
        int access = target.original.access;
        boolean bound = switch (call.getOpcode()) {
            case Opcodes.INVOKESTATIC -> (access & Opcodes.ACC_STATIC) != 0;
            case Opcodes.INVOKESPECIAL -> call.name.equals("<init>") || caller.name.equals(call.owner)
                    || call.owner.equals(caller.superName)
                    || caller.interfaces.contains(call.owner);
            case Opcodes.INVOKEVIRTUAL, Opcodes.INVOKEINTERFACE ->
                    (access & (Opcodes.ACC_PRIVATE | Opcodes.ACC_FINAL)) != 0
                            || (symbolic.access & Opcodes.ACC_FINAL) != 0;
            default -> false;
        };
        return bound ? target : null;
    }

    private static void rejectOpaqueAttributes(ClassNode c) {
        // An unparsed custom attribute can contain offsets or constant pool indices.
        if (c.attrs != null || c.fields.stream().anyMatch(f -> f.attrs != null)
                || c.methods.stream().anyMatch(m -> m.attrs != null)
                || (c.recordComponents != null && c.recordComponents.stream().anyMatch(r -> r.attrs != null))) {
            throw new IllegalArgumentException("Cannot relocate custom attributes in " + c.name);
        }
    }
}
