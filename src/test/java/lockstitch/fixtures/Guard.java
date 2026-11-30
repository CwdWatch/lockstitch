package lockstitch.fixtures;

/** One try region; the second division, outside it, throws when x == 6. */
public class Guard {
    public static int run(int x) {
        int r = 0;
        try {
            r = 100 / x;
        } catch (ArithmeticException e) {
            return -17;
        }
        if (x == 6) r += 1000 / (x - 6);
        return r + 3;
    }
}
