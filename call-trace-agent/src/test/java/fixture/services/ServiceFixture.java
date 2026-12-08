package fixture.services;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Synthetic application classes loaded and transformed by the prepared-agent integration test. */
public final class ServiceFixture {
    public interface Service {
        void poll();
    }

    public static final class Manager {
        private final Map<Class<?>, Service> services = new LinkedHashMap<>();

        public Manager(Service service) { services.put(Service.class, service); }
        public Service get(Class<?> type) { return services.get(type); }
        public void advance() {
            for (Service service : services.values()) service.poll();
        }
    }

    public interface Listener {
        void changed(String key, long count);
    }

    public static final class Panel {
        public final Listener listener =
                new Listener() {
                    public void changed(String key, long count) {
                        Panel.this.changes++;
                    }
                };
        public int changes;
    }

    public static final class Ticket<T> {
        final Object origin;
        final T actor;
        final Directory directory;

        public Ticket(Directory directory, T actor) {
            this.directory = directory;
            this.actor = actor;
            this.origin = null;
        }

        public T endpoint() {
            return actor;
        }
    }

    public static final class Directory {
        public final List<Ticket<Listener>> live = new ArrayList<>();

        public boolean vacant() {
            return live.isEmpty();
        }

        public Collection<Ticket<Listener>> everyone() {
            return live;
        }
    }

    public static final class Billing implements Service {
        public final Directory directory = new Directory();

        public void poll() {
            if (!directory.vacant()) recompute();
        }

        private void recompute() {
            String k = "key";
            long count = 1;
            inform(k, count);
        }

        private void inform(String k, long count) {
            for (var t : directory.everyone()) t.endpoint().changed(k, count);
        }

        private void unrelated() {
            System.out.println("other");
        }
    }

    private ServiceFixture() {}
}
