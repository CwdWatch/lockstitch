package lockstitch;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/** Which passes may transform which method. Methods added by earlier passes follow their class. */
final class Selection {
    static final Selection ALL = new Selection(EnumSet.allOf(Pass.class), null, null);

    private static final String OBFUSCATE = "Llockstitch/Obfuscate;";
    private static final String EXCLUDE = "Llockstitch/Exclude;";

    private final Set<Pass> enabled;
    private final Map<String, Set<Pass>> classes;
    private final Map<String, Set<Pass>> methods;

    private Selection(Set<Pass> enabled, Map<String, Set<Pass>> classes, Map<String, Set<Pass>> methods) {
        this.enabled = enabled;
        this.classes = classes;
        this.methods = methods;
    }

    /** Reads the annotations of the given class files. */
    static Selection of(Map<String, byte[]> classFiles, Set<Pass> enabled, boolean annotatedOnly) {
        var classes = new HashMap<String, Set<Pass>>();
        var methods = new HashMap<String, Set<Pass>>();
        classFiles.forEach((name, bytes) -> {
            var node = new ClassNode();
            new ClassReader(bytes).accept(node,
                    ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            boolean excluded = find(node.invisibleAnnotations, node.visibleAnnotations, EXCLUDE) != null;
            var classAnn = find(node.invisibleAnnotations, node.visibleAnnotations, OBFUSCATE);
            classes.put(node.name, passesOf(excluded, classAnn, annotatedOnly, enabled));
            for (var m : node.methods) {
                var ann = find(m.invisibleAnnotations, m.visibleAnnotations, OBFUSCATE);
                boolean skip = excluded || find(m.invisibleAnnotations, m.visibleAnnotations, EXCLUDE) != null;
                methods.put(key(node.name, m), passesOf(skip, ann != null ? ann : classAnn, annotatedOnly, enabled));
            }
        });
        return new Selection(enabled, classes, methods);
    }

    boolean enabled(Pass pass) {
        return enabled.contains(pass);
    }

    boolean allows(String owner, MethodNode m, Pass pass) {
        if (methods == null) return true;
        var set = methods.get(key(owner, m));
        if (set == null) set = classes.get(owner);
        return set != null && set.contains(pass);
    }

    /** Number of methods of the input that the pass may transform. */
    long count(Pass pass) {
        return methods == null ? 0 : methods.values().stream().filter(s -> s.contains(pass)).count();
    }

    private static Set<Pass> passesOf(boolean excluded, AnnotationNode ann, boolean annotatedOnly, Set<Pass> enabled) {
        var set = EnumSet.noneOf(Pass.class);
        if (excluded) return set;
        if (ann == null) {
            if (!annotatedOnly) set.addAll(enabled);
            return set;
        }
        List<?> values = ann.values;
        if (values != null) {
            for (int i = 0; i + 1 < values.size(); i += 2) {
                if (values.get(i).equals("passes")) for (Object id : (List<?>) values.get(i + 1)) set.add(Pass.parse((String) id));
            }
        }
        if (set.isEmpty()) set.addAll(EnumSet.allOf(Pass.class));
        set.retainAll(enabled);
        return set;
    }

    private static AnnotationNode find(List<AnnotationNode> a, List<AnnotationNode> b, String desc) {
        for (var list : new List[]{a, b}) {
            if (list == null) continue;
            for (Object o : list) if (((AnnotationNode) o).desc.equals(desc)) return (AnnotationNode) o;
        }
        return null;
    }

    private static String key(String owner, MethodNode m) {
        return owner + '.' + m.name + m.desc;
    }
}
