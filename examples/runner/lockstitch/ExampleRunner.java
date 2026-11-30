package lockstitch;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/**
 * Stand-in for the CLI until it is merged: ExampleRunner in.jar out.jar seed [passes].
 * Mirrors Lockstitch.protect for a subset of passes (bitserial,vm,scramble,keys).
 */
public final class ExampleRunner {
    public static void main(String[] a) throws Exception {
        int seed = Integer.parseInt(a[2]);
        Set<String> passes = new HashSet<>(Arrays.asList((a.length > 3 ? a[3] : "bitserial,vm,scramble,keys").split(",")));
        if (passes.size() == 4) {
            Files.deleteIfExists(Path.of(a[1]));
            Lockstitch.transform(Path.of(a[0]), Path.of(a[1]), seed);
            return;
        }
        var classes = new LinkedHashMap<String, byte[]>();
        try (var zf = new ZipFile(a[0])) {
            for (var e : Collections.list(zf.entries())) {
                if (e.getName().endsWith(".class")) {
                    String n = e.getName();
                    classes.put(n.substring(0, n.length() - 6), zf.getInputStream(e).readAllBytes());
                }
            }
        }
        Map<String, byte[]> cur = classes;
        Set<String> lowered = new HashSet<>();
        Lowering.Result extra = null;
        if (passes.contains("bitserial")) cur = BitSerial.transform(cur, seed);
        if (passes.contains("vm")) {
            var l = Lowering.transform(cur, seed);
            cur = l.classes();
            lowered.addAll(l.lowered());
            extra = l;
        }
        if (passes.contains("scramble")) cur = ConstantScramble.transform(cur, seed);
        if (passes.contains("keys")) cur = KeyThreading.transform(cur, seed, lowered, true);
        var res = new LinkedHashMap<>(cur);
        if (extra != null && extra.runtime() != null) res.put(extra.runtime().name(), extra.runtime().bytes());
        Files.deleteIfExists(Path.of(a[1]));
        try (var out = new ZipOutputStream(Files.newOutputStream(Path.of(a[1])))) {
            for (var e : res.entrySet()) {
                out.putNextEntry(new ZipEntry(e.getKey() + ".class"));
                out.write(e.getValue());
                out.closeEntry();
            }
        }
    }
}
