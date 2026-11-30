package lockstitch.fixtures;

import lockstitch.Exclude;
import lockstitch.Obfuscate;

@Obfuscate(passes = {"scramble", "keys"})
public class Marked {
    public static int first(int x) {
        return (x ^ 0x13572468) + 0x2468ace0;
    }

    @Exclude
    public static int second(int x) {
        return (x ^ 0x13572469) + 0x2468ace1;
    }
}
