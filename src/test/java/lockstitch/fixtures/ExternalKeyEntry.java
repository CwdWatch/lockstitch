package lockstitch.fixtures;

public class ExternalKeyEntry extends KeyEntry {
    @Override
    public int adjust(int value) {
        return value * 2;
    }
}
