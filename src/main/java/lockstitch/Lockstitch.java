package lockstitch;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

public final class Lockstitch {
    private Lockstitch() {}

    public static void main(String[] args) throws IOException {
        if (args.length != 3) throw new IllegalArgumentException("Usage: lockstitch input.jar output.jar seed");
        transform(Path.of(args[0]), Path.of(args[1]), Integer.parseInt(args[2]));
    }

    static void transform(Path input, Path output, int seed) throws IOException {
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)) throw new FileAlreadyExistsException(output.toString());
        try (var jar = new ZipFile(input.toFile())) {
            var classes = new LinkedHashMap<String, byte[]>();
            var names = new HashSet<String>();
            var entries = jar.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!names.add(name)) throw new IOException("Duplicate JAR entry: " + name);
                if (isSignature(name)) throw new IOException("Signed JAR is not supported: " + name);
                if (name.endsWith(".class")) {
                    if (name.startsWith("META-INF/versions/")) throw new IOException("Multi-release class: " + name);
                    try (var stream = jar.getInputStream(entry)) {
                        classes.put(internalName(name), stream.readAllBytes());
                    }
                }
            }
            var lowered = new java.util.HashSet<String>();
            var transformed = protect(classes, seed, lowered);
            for (var name : transformed.keySet()) {
                if (!classes.containsKey(name) && names.contains(name + ".class")) {
                    throw new IOException("Input already contains " + name);
                }
            }
            Path temp = Files.createTempFile(output.toAbsolutePath().getParent(), ".lockstitch-", ".jar");
            try {
                try (var out = new ZipOutputStream(Files.newOutputStream(temp))) {
                    entries = jar.entries();
                    while (entries.hasMoreElements()) {
                        var entry = entries.nextElement();
                        String name = entry.getName();
                        var copy = new ZipEntry(name);
                        copy.setTime(entry.getTime());
                        out.putNextEntry(copy);
                        if (name.endsWith(".class")) {
                            out.write(transformed.get(internalName(name)));
                        } else {
                            try (var stream = jar.getInputStream(entry)) {
                                stream.transferTo(out);
                            }
                        }
                        out.closeEntry();
                    }
                    for (var added : transformed.entrySet()) {
                        if (classes.containsKey(added.getKey())) continue;
                        out.putNextEntry(new ZipEntry(added.getKey() + ".class"));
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

    /**
     * Runs every pass. Bit loops first, so the original arithmetic becomes bit loops that the
     * VM then lowers. Constant scrambling comes before key threading, so key threading decodes
     * the scramble pool literals (including the stubs' stream seed cells) from the live key.
     * A separate Mba pass is left out: key threading already applies MBAs, and running both
     * makes methods exceed the JVM size limit. Adds the lowered method ids to lowered. The
     * generated interpreter class is added to the result after the passes.
     */
    static Map<String, byte[]> protect(Map<String, byte[]> classes, int seed, Set<String> lowered) {
        var serial = BitSerial.transform(classes, seed);
        var lowering = Lowering.transform(serial, seed);
        lowered.addAll(lowering.lowered());
        var scrambled = ConstantScramble.transform(lowering.classes(), seed);
        var result = new LinkedHashMap<>(KeyThreading.transform(scrambled, seed, lowering.lowered(), true));
        if (lowering.runtime() != null) result.put(lowering.runtime().name(), lowering.runtime().bytes());
        return result;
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
