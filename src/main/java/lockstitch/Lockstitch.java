package lockstitch;

import java.io.IOException;
import java.io.PrintStream;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.EnumSet;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class Lockstitch {
    private Lockstitch() {}

    private static final String USAGE = """
            Usage: lockstitch [options] input.jar output.jar

            Protects the classes of a JAR. Behavior stays identical.

            Options:
              --seed N          Integer seed. Same input, seed and options give the same output.
                                Default: random; the value used is printed.
              --passes LIST     Comma-separated passes, run in this fixed order:
                                bitserial, vm, scramble, keys. Default: all.
              --annotated-only  Transform only methods marked @lockstitch.Obfuscate
                                (or inside a class marked with it).
              --verbose         Print what was selected and transformed.
              --help            Show this text.
              --version         Show the version.

            Annotations (retention CLASS, removed from the output):
              @Obfuscate(passes = {...})  Select a method or class; passes narrows the pass set.
              @Exclude                    Keep a method or class untouched.

            Exit codes: 0 success, 1 failure, 2 usage error.
            """;

    record Options(int seed, Set<Pass> passes, boolean annotatedOnly, boolean verbose) {}

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    static int run(String[] args, PrintStream out, PrintStream err) {
        Integer seed = null;
        Set<Pass> passes = EnumSet.allOf(Pass.class);
        boolean annotatedOnly = false, verbose = false;
        var files = new ArrayList<String>();
        try {
            for (int i = 0; i < args.length; i++) {
                switch (args[i]) {
                    case "--help" -> {
                        out.print(USAGE);
                        return 0;
                    }
                    case "--version" -> {
                        String v = Lockstitch.class.getPackage().getImplementationVersion();
                        out.println("lockstitch " + (v == null ? "dev" : v));
                        return 0;
                    }
                    case "--seed" -> seed = Integer.parseInt(value(args, ++i));
                    case "--passes" -> {
                        passes = EnumSet.noneOf(Pass.class);
                        for (String id : value(args, ++i).split(",")) passes.add(Pass.parse(id.trim()));
                    }
                    case "--annotated-only" -> annotatedOnly = true;
                    case "--verbose" -> verbose = true;
                    default -> {
                        if (args[i].startsWith("--")) throw new IllegalArgumentException("Unknown option: " + args[i]);
                        files.add(args[i]);
                    }
                }
            }
            if (files.size() != 2) throw new IllegalArgumentException("Expected input.jar and output.jar");
        } catch (IllegalArgumentException e) {
            err.println("lockstitch: " + e.getMessage());
            err.println("Try 'lockstitch --help'.");
            return 2;
        }
        int used = seed != null ? seed : new SecureRandom().nextInt();
        out.println("seed: " + used);
        try {
            transform(Path.of(files.get(0)), Path.of(files.get(1)), new Options(used, passes, annotatedOnly, verbose), out);
            return 0;
        } catch (IOException | RuntimeException e) {
            err.println("lockstitch: " + e);
            return 1;
        }
    }

    private static String value(String[] args, int i) {
        if (i >= args.length) throw new IllegalArgumentException("Missing value for " + args[i - 1]);
        return args[i];
    }

    static void transform(Path input, Path output, int seed) throws IOException {
        transform(input, output, new Options(seed, EnumSet.allOf(Pass.class), false, false), System.out);
    }

    private static final LocalDateTime GENERATED_ENTRY_TIME = LocalDateTime.of(1980, 1, 1, 0, 0);

    static void transform(Path input, Path output, Options options, PrintStream log) throws IOException {
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(output.toString());
        try (var jar = new ZipFile(input.toFile())) {
            var classes = new LinkedHashMap<String, byte[]>();
            var names = new HashSet<String>();
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!names.add(name)) throw new IOException("Duplicate JAR entry: " + name);
                if (name.startsWith("META-INF/versions/")) {
                    throw new IOException("Multi-release JARs are not supported; remove entry: " + name);
                }
                if (isSignature(name)) {
                    throw new IOException("Signed JARs are not supported; remove signature entry: " + name);
                }
                if (name.endsWith(".class")) {
                    try (var stream = jar.getInputStream(entry)) {
                        classes.put(internalName(name), stream.readAllBytes());
                    }
                }
            }
            var lowered = new java.util.HashSet<String>();
            var transformed = protect(classes, options.seed(), lowered,
                    Selection.of(classes, options.passes(), options.annotatedOnly()), options.verbose() ? log : null);
            var generated = new TreeMap<String, byte[]>();
            for (var added : transformed.entrySet()) {
                if (classes.containsKey(added.getKey())) continue;
                String path = added.getKey() + ".class";
                if (names.contains(path) || generated.putIfAbsent(path, added.getValue()) != null) {
                    throw new IOException("Generated class collides with input JAR entry: " + path);
                }
            }

            Path temp = Files.createTempFile(output.toAbsolutePath().getParent(), ".lockstitch-", ".jar");
            try {
                try (var out = new ZipOutputStream(Files.newOutputStream(temp))) {
                    if (jar.getComment() != null) out.setComment(jar.getComment());
                    entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        var entry = entries.nextElement();
                        String name = entry.getName();
                        byte[] content;
                        boolean changed = false;
                        if (name.endsWith(".class")) {
                            content = transformed.get(internalName(name));
                            if (content == null) throw new IOException("Transformation lost input class: " + name);
                            changed = !Arrays.equals(content, classes.get(internalName(name)));
                        } else {
                            try (var stream = jar.getInputStream(entry)) {
                                content = stream.readAllBytes();
                            }
                        }
                        out.putNextEntry(copyForOutput(entry, content, changed));
                        out.write(content);
                        out.closeEntry();
                    }
                    for (var added : generated.entrySet()) {
                        var entry = new ZipEntry(added.getKey());
                        entry.setTimeLocal(GENERATED_ENTRY_TIME);
                        out.putNextEntry(entry);
                        out.write(added.getValue());
                        out.closeEntry();
                    }
                }
                Files.move(temp, output);
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    private static ZipEntry copyForOutput(ZipEntry original, byte[] content, boolean changed) {
        var copy = new ZipEntry(original);
        // ZipEntry's copy constructor does not copy these private FileTime fields on every JDK.
        if (original.getLastModifiedTime() != null) copy.setLastModifiedTime(original.getLastModifiedTime());
        if (original.getLastAccessTime() != null) copy.setLastAccessTime(original.getLastAccessTime());
        if (original.getCreationTime() != null) copy.setCreationTime(original.getCreationTime());
        copyExtendedTimestamps(original, copy);
        if (copy.getMethod() == ZipEntry.DEFLATED) {
            // ZipOutputStream recompresses data, so an input compressor's byte count is not reusable.
            copy.setCompressedSize(-1);
        } else if (changed && copy.getMethod() == ZipEntry.STORED) {
            var crc = new CRC32();
            crc.update(content);
            copy.setSize(content.length);
            copy.setCompressedSize(content.length);
            copy.setCrc(crc.getValue());
        }
        return copy;
    }

    /** Restores access/creation times that some ZipFile implementations expose only in the raw extra field. */
    private static void copyExtendedTimestamps(ZipEntry original, ZipEntry copy) {
        byte[] extra = original.getExtra();
        if (extra == null) return;
        for (int offset = 0; offset + 4 <= extra.length; ) {
            int tag = (extra[offset] & 0xff) | (extra[offset + 1] & 0xff) << 8;
            int length = (extra[offset + 2] & 0xff) | (extra[offset + 3] & 0xff) << 8;
            int data = offset + 4;
            if (data + length > extra.length) return;
            if (tag == 0x5455 && length >= 1) {
                int flags = extra[data] & 0xff;
                int cursor = data + 1;
                if ((flags & 1) != 0 && cursor + 4 <= data + length) {
                    copy.setLastModifiedTime(zipTime(extra, cursor));
                    cursor += 4;
                }
                if ((flags & 2) != 0 && cursor + 4 <= data + length) {
                    copy.setLastAccessTime(zipTime(extra, cursor));
                    cursor += 4;
                }
                if ((flags & 4) != 0 && cursor + 4 <= data + length) {
                    copy.setCreationTime(zipTime(extra, cursor));
                }
            }
            offset = data + length;
        }
    }

    private static java.nio.file.attribute.FileTime zipTime(byte[] extra, int offset) {
        int seconds = (extra[offset] & 0xff) | (extra[offset + 1] & 0xff) << 8
                | (extra[offset + 2] & 0xff) << 16 | (extra[offset + 3] & 0xff) << 24;
        return java.nio.file.attribute.FileTime.from(java.time.Instant.ofEpochSecond(seconds));
    }

    /**
     * Runs every pass. Bit loops first, so the original arithmetic becomes bit loops that the
     * VM then lowers. Constant scrambling comes before key threading, so key threading decodes
     * the scramble pool literals (including the stubs' stream seed cells) from the live key.
     * A separate Mba pass is left out: key threading already applies MBAs, and running both
     * makes methods exceed the JVM size limit. Adds the lowered method ids to lowered. The
     * generated interpreter class is added to the result after the passes.
     */
    static Map<String, byte[]> protect(Map<String, byte[]> classes, int seed, Set<String> lowered) {
        return protect(classes, seed, lowered, Selection.of(classes, EnumSet.allOf(Pass.class), false), null);
    }

    /** Selection is read from the input annotations, which are then removed from the classes. */
    static Map<String, byte[]> protect(Map<String, byte[]> input, int seed, Set<String> lowered, Selection selection,
            PrintStream log) {
        var classes = stripMarkers(input);
        var current = classes;
        if (selection.enabled(Pass.BITSERIAL)) current = BitSerial.transform(current, seed, selection);
        var lowering = selection.enabled(Pass.VM) ? Lowering.transform(current, seed, selection)
                : new Lowering.Result(current, Set.of(), null);
        lowered.addAll(lowering.lowered());
        current = lowering.classes();
        if (selection.enabled(Pass.SCRAMBLE)) current = ConstantScramble.transform(current, seed, selection);
        if (selection.enabled(Pass.KEYS)) current = KeyThreading.transform(current, seed, lowering.lowered(), true, selection);
        var result = new LinkedHashMap<>(current);
        if (lowering.runtime() != null
                && result.putIfAbsent(lowering.runtime().name(), lowering.runtime().bytes()) != null) {
            throw new IllegalStateException(
                    "Generated VM class collides with input class: " + lowering.runtime().name() + ".class");
        }
        if (log != null) {
            log.println("classes: " + input.size());
            for (var p : Pass.values()) {
                log.println(p.id() + ": " + (selection.enabled(p) ? selection.count(p) + " methods selected" : "off"));
            }
            log.println("vm-lowered methods: " + lowering.lowered().size());
        }
        return result;
    }

    private static final Set<String> MARKERS = Set.of("Llockstitch/Obfuscate;", "Llockstitch/Exclude;");

    /** Removes the lockstitch annotations from classes and methods, so the output needs no runtime dependency. */
    static Map<String, byte[]> stripMarkers(Map<String, byte[]> classes) {
        var out = new LinkedHashMap<String, byte[]>();
        classes.forEach((name, bytes) -> {
            boolean[] found = {false};
            var reader = new ClassReader(bytes);
            var writer = new ClassWriter(reader, 0);
            reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
                @Override public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                    if (MARKERS.contains(desc)) {
                        found[0] = true;
                        return null;
                    }
                    return super.visitAnnotation(desc, visible);
                }

                @Override public MethodVisitor visitMethod(int access, String n, String d, String sig, String[] ex) {
                    return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access, n, d, sig, ex)) {
                        @Override public AnnotationVisitor visitAnnotation(String desc, boolean visible) {
                            if (MARKERS.contains(desc)) {
                                found[0] = true;
                                return null;
                            }
                            return super.visitAnnotation(desc, visible);
                        }
                    };
                }
            }, 0);
            out.put(name, found[0] ? writer.toByteArray() : bytes);
        });
        return out;
    }

    private static String internalName(String path) {
        return path.substring(0, path.length() - ".class".length());
    }

    private static boolean isSignature(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/") || upper.indexOf('/', 9) >= 0) return false;
        String leaf = upper.substring(9);
        return leaf.startsWith("SIG-") || leaf.endsWith(".SF") || leaf.endsWith(".RSA")
                || leaf.endsWith(".DSA") || leaf.endsWith(".EC");
    }
}
