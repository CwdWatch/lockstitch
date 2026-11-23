package lockstitch.fixtures;

public final class KeyBox {
    public final int value;

    public KeyBox() {
        this(31);
    }

    public KeyBox(int value) {
        this.value = value + 7;
    }

    public static KeyBox left(int value) {
        return new KeyBox(value);
    }

    public static KeyBox right(int value) {
        return new KeyBox(value);
    }

    public static KeyBox empty() {
        return new KeyBox();
    }

    public static int forward() {
        return KeyEntry.literal();
    }
}
