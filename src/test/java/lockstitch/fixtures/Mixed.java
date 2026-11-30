package lockstitch.fixtures;

import lockstitch.Exclude;
import lockstitch.Obfuscate;

/** Selection fixture: one method per annotation case. */
public class Mixed {
    public static int plain(int x) {
        int h = x * 31 + 1234567;
        for (int i = 0; i < 5; i++) h = (h ^ (h >>> 3)) + 0x5a5a5a5a;
        return h;
    }

    @Obfuscate
    public static int marked(int x) {
        int h = x * 37 + 7654321;
        for (int i = 0; i < 5; i++) h = (h ^ (h >>> 5)) + 0x3c3c3c3c;
        return h;
    }

    @Obfuscate(passes = "scramble")
    public static int scrambled(int x) {
        return (x ^ 0x13572468) + 0x2468ace0;
    }

    @Exclude
    public static int excluded(int x) {
        int h = x * 41 + 1357911;
        for (int i = 0; i < 5; i++) h = (h ^ (h >>> 2)) + 0x7e7e7e7e;
        return h;
    }

    public static int all(int x) {
        return plain(x) + marked(x) + scrambled(x) + excluded(x);
    }
}
