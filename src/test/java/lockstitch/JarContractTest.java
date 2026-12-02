package lockstitch;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import lockstitch.fixtures.KeySteps;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassWriter;

class JarContractTest {
    @TempDir Path dir;

    private record Result(int code, String out, String err) {}

    private Result run(String... args) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int code = Lockstitch.run(args, new PrintStream(stdout), new PrintStream(stderr));
        return new Result(code, stdout.toString(), stderr.toString());
    }

    private static byte[] bytes(Class<?> type) throws Exception {
        String resource = "/" + type.getName().replace('.', '/') + ".class";
        try (var in = type.getResourceAsStream(resource)) {
            return in.readAllBytes();
        }
    }

    private Path simpleJar(Path path, String className, byte[] classBytes) throws Exception {
        try (var out = new ZipOutputStream(Files.newOutputStream(path))) {
            out.putNextEntry(new ZipEntry(className + ".class"));
            out.write(classBytes);
            out.closeEntry();
            out.putNextEntry(new ZipEntry("META-INF/services/example.Service"));
            out.write("implementation.Name\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return path;
    }

    @Test
    void fixedSeedProducesIdenticalJarAndSortedEpochDatedGeneratedEntries() throws Exception {
        String name = VerifierMain.class.getName().replace('.', '/');
        Path input = simpleJar(dir.resolve("input.jar"), name, bytes(VerifierMain.class));
        Path first = dir.resolve("first.jar");
        Path second = dir.resolve("second.jar");
        assertEquals(0, run("--seed", "781", "--passes", "vm", input.toString(), first.toString()).code());
        assertEquals(0, run("--seed", "781", "--passes", "vm", input.toString(), second.toString()).code());
        assertArrayEquals(Files.readAllBytes(first), Files.readAllBytes(second));

        Set<String> inputNames = new HashSet<>();
        try (var zip = new ZipFile(input.toFile())) {
            zip.stream().forEach(e -> inputNames.add(e.getName()));
        }
        try (var zip = new ZipFile(first.toFile())) {
            List<String> generated = zip.stream().map(ZipEntry::getName)
                    .filter(n -> !inputNames.contains(n)).toList();
            assertFalse(generated.isEmpty());
            var sorted = new ArrayList<>(generated);
            sorted.sort(Comparator.naturalOrder());
            assertEquals(sorted, generated);
            for (String generatedName : generated) {
                assertEquals(LocalDateTime.of(1980, 1, 1, 0, 0),
                        zip.getEntry(generatedName).getTimeLocal());
            }
        }
    }

    @Test
    void preservesZipMetadataAndResourceBytesWhileRepairingStoredClassFields() throws Exception {
        String className = KeySteps.class.getName().replace('.', '/') + ".class";
        byte[] originalClass = bytes(KeySteps.class);
        byte[] service = "one.Provider\ntwo.Provider\n".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] customExtra = {0x34, 0x12, 2, 0, 0x55, 0x66};
        FileTime modified = FileTime.from(Instant.parse("2021-02-03T04:05:06Z"));
        FileTime accessed = FileTime.from(Instant.parse("2021-02-04T04:05:06Z"));
        FileTime created = FileTime.from(Instant.parse("2021-02-05T04:05:06Z"));
        Path input = dir.resolve("metadata-input.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(input))) {
            out.setComment("archive-comment");
            var clazz = new ZipEntry(className);
            clazz.setMethod(ZipEntry.STORED);
            clazz.setComment("class-comment");
            clazz.setExtra(customExtra);
            clazz.setLastModifiedTime(modified);
            clazz.setLastAccessTime(accessed);
            clazz.setCreationTime(created);
            setStoredFields(clazz, originalClass);
            out.putNextEntry(clazz);
            out.write(originalClass);
            out.closeEntry();

            var resource = new ZipEntry("META-INF/services/example.Service");
            resource.setMethod(ZipEntry.DEFLATED);
            resource.setComment("service-comment");
            resource.setExtra(customExtra);
            resource.setLastModifiedTime(modified);
            resource.setLastAccessTime(accessed);
            resource.setCreationTime(created);
            out.putNextEntry(resource);
            out.write(service);
            out.closeEntry();
        }

        Path output = dir.resolve("metadata-output.jar");
        assertEquals(0, run("--seed", "91", "--passes", "scramble", input.toString(), output.toString()).code());
        try (var before = new ZipFile(input.toFile()); var after = new ZipFile(output.toFile())) {
            assertEquals(before.getComment(), after.getComment());
            var beforeClass = before.getEntry(className);
            var afterClass = after.getEntry(className);
            assertMetadataEquals(beforeClass, afterClass);
            byte[] changed = after.getInputStream(afterClass).readAllBytes();
            assertFalse(java.util.Arrays.equals(originalClass, changed));
            var crc = new CRC32();
            crc.update(changed);
            assertEquals(changed.length, afterClass.getSize());
            assertEquals(changed.length, afterClass.getCompressedSize());
            assertEquals(crc.getValue(), afterClass.getCrc());

            var beforeService = before.getEntry("META-INF/services/example.Service");
            var afterService = after.getEntry("META-INF/services/example.Service");
            assertMetadataEquals(beforeService, afterService);
            assertArrayEquals(service, after.getInputStream(afterService).readAllBytes());
        }
    }

    @Test
    void rejectsGeneratedClassNameCollisionWithoutPublishingOutput() throws Exception {
        String inputName = VerifierMain.class.getName().replace('.', '/');
        byte[] inputClass = bytes(VerifierMain.class);
        Path probe = simpleJar(dir.resolve("probe.jar"), inputName, inputClass);
        Path probeOutput = dir.resolve("probe-output.jar");
        assertEquals(0, run("--seed", "144", "--passes", "vm", probe.toString(), probeOutput.toString()).code());
        String generated;
        try (var zip = new ZipFile(probeOutput.toFile())) {
            generated = zip.stream().map(ZipEntry::getName)
                    .filter(n -> n.endsWith(".class") && !n.equals(inputName + ".class"))
                    .findFirst().orElseThrow();
        }

        Path collision = dir.resolve("collision.jar");
        try (var out = new ZipOutputStream(Files.newOutputStream(collision))) {
            out.putNextEntry(new ZipEntry(inputName + ".class"));
            out.write(inputClass);
            out.closeEntry();
            out.putNextEntry(new ZipEntry(generated));
            out.write(emptyClass(generated.substring(0, generated.length() - ".class".length())));
            out.closeEntry();
        }
        Path output = dir.resolve("collision-output.jar");
        Result result = run("--seed", "144", "--passes", "vm", collision.toString(), output.toString());
        assertEquals(0, result.code(), result.err());
        try (var zip = new ZipFile(output.toFile())) {
            assertArrayEquals(emptyClass(generated.substring(0, generated.length() - ".class".length())),
                    zip.getInputStream(zip.getEntry(generated)).readAllBytes());
            assertTrue(zip.stream().filter(e -> e.getName().endsWith(".class")
                    && !e.getName().equals(inputName + ".class") && !e.getName().equals(generated)).count() >= 1,
                    "the allocator must choose another generated class name");
        }
    }

    @Test
    void transformedJarRunsWithFullVerificationAndSameBehavior() throws Exception {
        String inputName = VerifierMain.class.getName().replace('.', '/');
        Path input = simpleJar(dir.resolve("verify-input.jar"), inputName, bytes(VerifierMain.class));
        Path output = dir.resolve("verify-output.jar");
        assertEquals(0, run("--seed", "202", input.toString(), output.toString()).code());
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        var process = new ProcessBuilder(java.toString(), "-Xverify:all", "-cp", output.toString(),
                VerifierMain.class.getName()).redirectErrorStream(true).start();
        String text = new String(process.getInputStream().readAllBytes()).trim();
        assertEquals(0, process.waitFor(), text);
        assertEquals(Integer.toString(VerifierMain.value(9)), text);
    }

    private static void setStoredFields(ZipEntry entry, byte[] content) {
        var crc = new CRC32();
        crc.update(content);
        entry.setSize(content.length);
        entry.setCompressedSize(content.length);
        entry.setCrc(crc.getValue());
    }

    private static void assertMetadataEquals(ZipEntry expected, ZipEntry actual) {
        assertEquals(expected.getMethod(), actual.getMethod());
        assertEquals(expected.getComment(), actual.getComment());
        assertEquals(expected.getLastModifiedTime(), actual.getLastModifiedTime());
        assertEquals(expected.getLastAccessTime(), actual.getLastAccessTime());
        assertEquals(expected.getCreationTime(), actual.getCreationTime());
        assertArrayEquals(extraField(expected.getExtra(), 0x1234), extraField(actual.getExtra(), 0x1234));
    }

    private static byte[] extraField(byte[] extra, int wantedTag) {
        if (extra == null) return null;
        for (int offset = 0; offset + 4 <= extra.length; ) {
            int tag = (extra[offset] & 0xff) | (extra[offset + 1] & 0xff) << 8;
            int length = (extra[offset + 2] & 0xff) | (extra[offset + 3] & 0xff) << 8;
            int data = offset + 4;
            if (data + length > extra.length) return null;
            if (tag == wantedTag) return java.util.Arrays.copyOfRange(extra, data, data + length);
            offset = data + length;
        }
        return null;
    }

    private static byte[] emptyClass(String internalName) {
        var writer = new ClassWriter(0);
        writer.visit(V17, ACC_PUBLIC | ACC_FINAL, internalName, null, "java/lang/Object", null);
        writer.visitEnd();
        return writer.toByteArray();
    }

    public static final class VerifierMain {
        private VerifierMain() {}

        static int value(int n) {
            int x = n * 31 + 7;
            return (x ^ (x >>> 3)) + 5;
        }

        public static void main(String[] args) {
            System.out.println(value(9));
        }
    }
}
