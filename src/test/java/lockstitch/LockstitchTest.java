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
        Lockstitch.main(new String[]{input.toString(), output.toString(), "-20"});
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
}
