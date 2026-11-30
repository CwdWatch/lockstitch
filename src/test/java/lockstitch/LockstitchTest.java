package lockstitch;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import lockstitch.fixtures.KeySteps;
import lockstitch.fixtures.Marked;
import lockstitch.fixtures.Mixed;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.tree.ClassNode;
import static org.objectweb.asm.Opcodes.ACC_PUBLIC;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LockstitchTest {
    @TempDir Path dir;

    private Path jar(Map<String, byte[]> entries) throws IOException {
        Path input = dir.resolve("input.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(input))) {
            for (var entry : entries.entrySet()) {
                out.putNextEntry(new ZipEntry(entry.getKey()));
                out.write(entry.getValue());
                out.closeEntry();
            }
        }
        return input;
    }

    @Test
    void cliAppliesClassSetTransformAndPreservesResources() throws Exception {
        String name = KeySteps.class.getName().replace('.', '/');
        byte[] bytes;
        try (var stream = KeySteps.class.getResourceAsStream("KeySteps.class")) {
            bytes = stream.readAllBytes();
        }
        var manifest = "Manifest-Version: 1.0\r\nFoo: bar\r\n\r\n".getBytes(StandardCharsets.UTF_8);
        var resource = new byte[]{0, -1, 28};
        Path input = jar(Map.of(name + ".class", bytes, "META-INF/MANIFEST.MF", manifest,
                "data/", new byte[0], "data/item", resource));
        Path output = dir.resolve("output.jar");
        var out = new java.io.ByteArrayOutputStream();
        assertEquals(0, Lockstitch.run(new String[]{"--seed", "-20", input.toString(), output.toString()},
                new java.io.PrintStream(out), System.err));
        assertEquals("seed: -20", out.toString().trim());
        try (var result = new ZipFile(output.toFile())) {
            assertTrue(result.getEntry("data/").isDirectory());
            assertArrayEquals(resource, result.getInputStream(result.getEntry("data/item")).readAllBytes());
            assertArrayEquals(manifest, result.getInputStream(result.getEntry("META-INF/MANIFEST.MF")).readAllBytes());
            assertArrayEquals(Lockstitch.protect(Map.of(name, bytes), -20, new java.util.HashSet<>()).get(name),
                    result.getInputStream(result.getEntry(name + ".class")).readAllBytes());
        }
    }

    @Test
    void rejectsSignatureAndVersionedClassWithoutPublishing() throws Exception {
        Path output = dir.resolve("output.jar");
        for (String unsupported : new String[]{"META-INF/test.sF", "META-INF/versions/17/X.class"}) {
            Path input = jar(Map.of(unsupported, new byte[]{1}));
            var error = assertThrows(IOException.class, () -> Lockstitch.transform(input, output, 0));
            assertTrue(error.getMessage().contains(unsupported));
            assertFalse(Files.exists(output));
        }
    }

    @Test
    void neverReplacesAnExistingFile() throws Exception {
        Path input = jar(Map.of("item", new byte[]{2}));
        byte[] original = Files.readAllBytes(input);
        Path output = Files.write(dir.resolve("output.jar"), new byte[]{3});
        assertThrows(FileAlreadyExistsException.class, () -> Lockstitch.transform(input, output, 1));
        assertThrows(FileAlreadyExistsException.class, () -> Lockstitch.transform(input, input, 1));
        assertArrayEquals(new byte[]{3}, Files.readAllBytes(output));
        assertArrayEquals(original, Files.readAllBytes(input));
    }

    // ---- command line ----

    private record Result(int code, String out, String err) {}

    private static Result run(String... args) {
        var out = new java.io.ByteArrayOutputStream();
        var err = new java.io.ByteArrayOutputStream();
        int code = Lockstitch.run(args, new java.io.PrintStream(out), new java.io.PrintStream(err));
        return new Result(code, out.toString(), err.toString());
    }

    private Path mixedJar() throws Exception {
        return jar(Map.of("lockstitch/fixtures/Mixed.class", BehaviorSupport.bytes(Mixed.class),
                "lockstitch/fixtures/Marked.class", BehaviorSupport.bytes(Marked.class)));
    }

    private static Map<String, byte[]> read(Path jar) throws IOException {
        var classes = new java.util.TreeMap<String, byte[]>();
        try (var zip = new ZipFile(jar.toFile())) {
            for (var e : java.util.Collections.list(zip.entries())) {
                if (e.getName().endsWith(".class")) {
                    classes.put(e.getName().replace(".class", ""), zip.getInputStream(e).readAllBytes());
                }
            }
        }
        return classes;
    }

    /** The method, written alone into an empty class, so equal bodies give equal bytes. */
    private static byte[] methodBytes(byte[] clazz, String name) {
        var node = new ClassNode();
        new ClassReader(clazz).accept(node, 0);
        var m = node.methods.stream().filter(x -> x.name.equals(name)).findFirst().orElseThrow();
        m.visibleAnnotations = null;
        m.invisibleAnnotations = null;
        var writer = new ClassWriter(0);
        writer.visit(node.version, ACC_PUBLIC, "T", null, "java/lang/Object", null);
        m.accept(writer);
        return writer.toByteArray();
    }

    private static boolean changed(Map<String, byte[]> before, Map<String, byte[]> after, String cls, String method) {
        return !java.util.Arrays.equals(methodBytes(before.get(cls), method), methodBytes(after.get(cls), method));
    }

    @Test
    void helpAndVersionExitZero() {
        var help = run("--help");
        assertEquals(0, help.code());
        assertTrue(help.out().contains("--annotated-only"));
        assertEquals(0, run("--version").code());
    }

    @Test
    void usageErrorsExitTwo() {
        for (var args : new String[][]{{}, {"a.jar"}, {"a.jar", "b.jar", "c.jar"}, {"--bogus", "a", "b"},
                {"--seed"}, {"--seed", "x", "a", "b"}, {"--passes", "vm,nope", "a", "b"}}) {
            assertEquals(2, run(args).code(), String.join(" ", args));
        }
    }

    @Test
    void failureExitsOne() throws Exception {
        var result = run(dir.resolve("missing.jar").toString(), dir.resolve("out.jar").toString());
        assertEquals(1, result.code());
        assertFalse(Files.exists(dir.resolve("out.jar")));
    }

    @Test
    void randomSeedIsPrintedAndReproduces() throws Exception {
        Path input = mixedJar();
        Path first = dir.resolve("first.jar");
        var run = run(input.toString(), first.toString());
        assertEquals(0, run.code());
        assertTrue(run.out().startsWith("seed: "));
        String seed = run.out().lines().findFirst().orElseThrow().substring("seed: ".length());
        Path second = dir.resolve("second.jar");
        assertEquals(0, run("--seed", seed, input.toString(), second.toString()).code());
        assertEquals(read(first).keySet(), read(second).keySet());
        read(first).forEach((name, bytes) -> assertArrayEquals(bytes, read2(second).get(name), name));
    }

    private static Map<String, byte[]> read2(Path jar) {
        try {
            return read(jar);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void passesOptionRestrictsPasses() throws Exception {
        Path input = mixedJar();
        Path output = dir.resolve("scramble.jar");
        assertEquals(0, run("--seed", "5", "--passes", "scramble", input.toString(), output.toString()).code());
        var before = read(input);
        var after = read(output);
        assertEquals(before.keySet(), after.keySet(), "no VM runtime class");
        assertTrue(changed(before, after, "lockstitch/fixtures/Mixed", "plain"));
        assertTrue(after.get("lockstitch/fixtures/Mixed").length > 0);
        assertFalse(new String(after.get("lockstitch/fixtures/Mixed"), java.nio.charset.StandardCharsets.ISO_8859_1)
                .contains("$lockstitch$"));
    }

    @Test
    void annotatedOnlyChangesOnlyAnnotatedMethods() throws Exception {
        Path input = mixedJar();
        Path output = dir.resolve("annotated.jar");
        assertEquals(0, run("--seed", "5", "--annotated-only", input.toString(), output.toString()).code());
        var before = read(input);
        var after = read(output);
        String mixed = "lockstitch/fixtures/Mixed";
        assertFalse(changed(before, after, mixed, "plain"));
        assertFalse(changed(before, after, mixed, "excluded"));
        assertFalse(changed(before, after, mixed, "all"));
        assertTrue(changed(before, after, mixed, "marked"));
        assertTrue(changed(before, after, mixed, "scrambled"));
        // class-level annotation with passes scramble,keys; @Exclude wins on a method
        assertTrue(changed(before, after, "lockstitch/fixtures/Marked", "first"));
        assertFalse(changed(before, after, "lockstitch/fixtures/Marked", "second"));
        assertBehavior(after);
    }

    @Test
    void withoutAnnotatedOnlyEverythingButExcludedChanges() throws Exception {
        Path input = mixedJar();
        Path output = dir.resolve("all.jar");
        assertEquals(0, run("--seed", "5", input.toString(), output.toString()).code());
        var before = read(input);
        var after = read(output);
        String mixed = "lockstitch/fixtures/Mixed";
        assertTrue(changed(before, after, mixed, "plain"));
        assertTrue(changed(before, after, mixed, "marked"));
        assertFalse(changed(before, after, mixed, "excluded"));
        assertFalse(changed(before, after, "lockstitch/fixtures/Marked", "second"));
        assertBehavior(after);
    }

    @Test
    void annotationsAreRemovedFromOutput() throws Exception {
        Path input = mixedJar();
        for (String mode : new String[]{"--annotated-only", "--verbose"}) {
            Path output = dir.resolve("strip" + mode.length() + ".jar");
            assertEquals(0, run("--seed", "5", mode, input.toString(), output.toString()).code());
            for (var bytes : read(output).values()) {
                String text = new String(bytes, java.nio.charset.StandardCharsets.ISO_8859_1);
                assertFalse(text.contains("lockstitch/Obfuscate"));
                assertFalse(text.contains("lockstitch/Exclude"));
            }
        }
    }

    private void assertBehavior(Map<String, byte[]> after) throws Exception {
        var copy = BehaviorSupport.define(after, Mixed.class);
        assertNotSame(Mixed.class, copy);
        BehaviorSupport.assertSameBehavior(Mixed.class, copy);
    }

    @Test
    void fatJarRuns() throws Exception {
        String jar = System.getProperty("lockstitch.fatJar");
        Path input = mixedJar();
        Path output = dir.resolve("fat.jar");
        var process = new ProcessBuilder("java", "-jar", jar, "--seed", "3", input.toString(), output.toString())
                .redirectErrorStream(true).start();
        String text = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), text);
        assertTrue(text.contains("seed: 3"));
        assertTrue(Files.exists(output));
        var help = new ProcessBuilder("java", "-jar", jar, "--help").redirectErrorStream(true).start();
        assertTrue(new String(help.getInputStream().readAllBytes()).contains("Usage: lockstitch"));
        assertEquals(0, help.waitFor());
    }
}
