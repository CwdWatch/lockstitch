package lockstitch;

import java.util.Locale;

enum Pass {
    BITSERIAL, VM, SCRAMBLE, KEYS;

    String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    static Pass parse(String id) {
        for (var p : values()) if (p.id().equals(id)) return p;
        throw new IllegalArgumentException("Unknown pass: " + id + " (expected bitserial, vm, scramble, keys)");
    }
}
