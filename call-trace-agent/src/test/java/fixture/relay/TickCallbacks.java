package fixture.relay;

import java.util.function.Consumer;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

public final class TickCallbacks {
    public static void onTick(ServerTickEvent.Post event, Runnable task, Consumer<Object> callback, Object input) {
        task.run();
        callback.accept(input);
    }

    public static void unrelated(Runnable task) { task.run(); }

    public static void onLevelTick(LevelTickEvent.Post event, Consumer<Object> callback, Object input) {
        callback.accept(input);
    }

    public static final class Task implements Runnable {
        public int runs;
        public void run() { runs++; }
        public boolean equals(Object other) { return other instanceof Task; }
        public int hashCode() { return 1; }
    }

    public static final class Located implements Consumer<Object> {
        public Object value;
        public void accept(Object input) { value = input; }
    }

    public static final class Opaque implements Consumer<Object> {
        public void accept(Object input) {
            if (input == null) throw RelayFixture.ERROR;
        }
    }
}
