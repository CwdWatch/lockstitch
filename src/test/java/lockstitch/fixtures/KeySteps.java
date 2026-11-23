package lockstitch.fixtures;

public class KeySteps {
    public static long step(long value, double scale, int depth) {
        long next = value + (long) scale;
        try {
            if (depth < 0) throw new IllegalArgumentException();
            if (depth == 0) return next;
            return step(next, scale, depth - 1);
        } catch (IllegalArgumentException e) {
            return -next;
        }
    }
}
