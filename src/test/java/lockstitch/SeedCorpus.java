package lockstitch;

import java.util.ArrayList;
import java.util.List;

/** Fixed pairwise corpus shared by generated programs, transformation seeds, and calls. */
final class SeedCorpus {
    private SeedCorpus() {}

    static final int[] EDGE = {0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE,
            0x55555555, 0xAAAAAAAA, 0x12345678};

    static int passSeed(int programIndex) {
        return EDGE[(programIndex * 3 + 1) % EDGE.length];
    }

    static List<Object[]> arguments(Class<?>[] parameterTypes) {
        if (parameterTypes.length == 0) return List.<Object[]>of(new Object[0]);
        var out = new ArrayList<Object[]>();
        for (int row = 0; row < EDGE.length; row++) {
            var args = new Object[parameterTypes.length];
            for (int column = 0; column < parameterTypes.length; column++) {
                int value = EDGE[(row + column * 3) % EDGE.length];
                if (parameterTypes[column] == long.class) args[column] = wide(value);
                else args[column] = value;
            }
            out.add(args);
        }
        return out;
    }

    private static long wide(int value) {
        return ((long) value << 32) ^ Integer.toUnsignedLong(Integer.rotateLeft(value, 13));
    }
}
