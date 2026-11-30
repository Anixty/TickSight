package fixture.ticksight;

public final class ShutdownTarget {
    public int doubleValue(int value) { return value * 2; }

    public static final class Late {
        public int increment(int value) { return value + 1; }
    }
}
