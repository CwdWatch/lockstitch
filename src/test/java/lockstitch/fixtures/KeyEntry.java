package lockstitch.fixtures;

public class KeyEntry implements Adjustment {
    public static long start(long value, double scale, int depth) {
        long offset = (long) scale;
        return KeySteps.step(value + offset, scale, depth) - offset;
    }

    public static long alternate(long value, double scale, int depth) {
        return KeySteps.step(value, scale, depth) + 97L;
    }

    public static int literal() {
        return 0x13579bdf;
    }

    public static long wideLiteral() {
        return 0x13579bdf2468ace0L;
    }

    @Override
    public int adjust(int value) {
        return Adjustment.super.adjust(value);
    }

    public static int use(KeyEntry receiver) {
        return receiver.adjust(10);
    }
}
