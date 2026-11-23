package lockstitch.fixtures;

import java.util.function.IntUnaryOperator;

public interface Adjustment {
    default int adjust(int value) {
        return value + 1;
    }

    static int viaInterface(Adjustment receiver, int value) {
        return receiver.adjust(value);
    }

    static IntUnaryOperator reference(Adjustment receiver) {
        return receiver::adjust;
    }
}
