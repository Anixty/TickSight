package fixture.ticksight;

/** A stable call tree and distinct class identities for prepare tests. */
public final class PrepareTargets {
    private PrepareTargets() { }

    public static Class<?>[] classes() {
        return new Class<?>[]{Root.class, Branch.class, Leaf.class, Repeated.class, Tail.class, End.class,
                ExtraOne.class, ExtraTwo.class, ExtraThree.class, ExtraFour.class, ExtraFive.class, ExtraSix.class};
    }

    public static Class<?>[] rampClasses() {
        return new Class<?>[]{Root.class, Branch.class, Leaf.class, Repeated.class, Tail.class, End.class,
                ExtraOne.class, ExtraTwo.class, ExtraThree.class, ExtraFour.class, ExtraFive.class, ExtraSix.class,
                Ramp01.class, Ramp02.class, Ramp03.class, Ramp04.class, Ramp05.class, Ramp06.class, Ramp07.class,
                Ramp08.class, Ramp09.class, Ramp10.class, Ramp11.class, Ramp12.class, Ramp13.class, Ramp14.class,
                Ramp15.class, Ramp16.class};
    }

    public static final class Root {
        public static int run(int value) {
            return Branch.run(value) + Repeated.run(value) + Repeated.run(value + 1);
        }
    }

    public static final class Branch {
        public static int run(int value) {
            return Leaf.run(value) + Tail.run(value);
        }
    }

    public static final class Leaf {
        public static int run(int value) { return value * 2; }
    }

    public static final class Repeated {
        public static int run(int value) { return End.run(value) + 1; }
    }

    public static final class Tail {
        public static int run(int value) { return End.run(value + 3); }
    }

    public static final class End {
        public static int run(int value) { return value + 5; }
    }

    public static final class ExtraOne { public static int run() { return 1; } }
    public static final class ExtraTwo { public static int run() { return 2; } }
    public static final class ExtraThree { public static int run() { return 3; } }
    public static final class ExtraFour { public static int run() { return 4; } }
    public static final class ExtraFive { public static int run() { return 5; } }
    public static final class ExtraSix { public static int run() { return 6; } }

    public static final class Ramp01 { public static int run() { return 1; } }
    public static final class Ramp02 { public static int run() { return 2; } }
    public static final class Ramp03 { public static int run() { return 3; } }
    public static final class Ramp04 { public static int run() { return 4; } }
    public static final class Ramp05 { public static int run() { return 5; } }
    public static final class Ramp06 { public static int run() { return 6; } }
    public static final class Ramp07 { public static int run() { return 7; } }
    public static final class Ramp08 { public static int run() { return 8; } }
    public static final class Ramp09 { public static int run() { return 9; } }
    public static final class Ramp10 { public static int run() { return 10; } }
    public static final class Ramp11 { public static int run() { return 11; } }
    public static final class Ramp12 { public static int run() { return 12; } }
    public static final class Ramp13 { public static int run() { return 13; } }
    public static final class Ramp14 { public static int run() { return 14; } }
    public static final class Ramp15 { public static int run() { return 15; } }
    public static final class Ramp16 { public static int run() { return 16; } }
}
