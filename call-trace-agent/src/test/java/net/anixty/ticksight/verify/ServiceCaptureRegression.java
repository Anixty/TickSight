package net.anixty.ticksight.verify;

import fixture.services.ServiceFixture.*;
import net.anixty.ticksight.agent.LocationRecorder;
import net.anixty.ticksight.agent.PreparedAgent;
import net.minecraft.server.MinecraftServer;

import java.util.HashSet;
import java.util.Map;

import static net.anixty.ticksight.agent.LocationRecorder.*;

/** Uses only public capture entry points. The javaagent must discover and connect every probe. */
public final class ServiceCaptureRegression {
    public static void main(String[] args) {
        var server = new MinecraftServer();
        var firstService = new Billing();
        var secondService = new Billing();
        var first = new Manager(firstService);
        var second = new Manager(secondService);
        var a = new Panel();
        var b = new Panel();
        var replacement = new Panel();
        firstService.directory.live.add(new Ticket<>(firstService.directory, a.listener));
        secondService.directory.live.add(new Ticket<>(secondService.directory, b.listener));
        Map<Panel, Integer> panels = Map.of(a, 10, b, 20, replacement, 30);
        int[] lookups = {0};
        var bridge = new Bridge() {
            public boolean isServer(Object value) { return value == server; }
            public Point locate(int kind, Object receiver, Object first, Object second, Object world) { return null; }
            public Point receiver(Object receiver) { return null; }
            public Point subscriberHost(Object recipient) {
                lookups[0]++;
                if (!(recipient instanceof Panel panel)) return null;
                return new Point("fixture", panels.get(panel), 64, 0, "block_entity", "fixture:panel", null, null, true);
            }
            public void tickStarted(int n, long millis, long nanos) {}
            public void tickEnded() {}
        };
        var prepared = new PreparedAgent(false, true, 32L << 20);
        prepared.install(MinecraftServer.class, null);
        try {
            first.advance();
            if (lookups[0] != 0 || a.changes != 1) throw new AssertionError("idle hooks ran");
            verify(capture(prepared, bridge, server, first, second), 10, 20);
            firstService.directory.live.clear();
            firstService.directory.live.add(new Ticket<>(firstService.directory, replacement.listener));
            verify(capture(prepared, bridge, server, first, second), 30, 20);
            int measured = lookups[0];
            first.advance();
            if (measured == 0 || measured != lookups[0] || a.changes != 3 || b.changes != 4 || replacement.changes != 3)
                throw new AssertionError("subscriber capture changed application delivery or outlived capture");
        } finally {
            prepared.restore();
        }
        System.out.println("PASS prepared service capture: independent managers, live recipients, exclusive time, replacement and idle");
    }

    private static Report capture(PreparedAgent prepared, Bridge bridge, MinecraftServer server, Manager first, Manager second) {
        var recorder = new LocationRecorder(bridge, 5_000_000_000L, 32L << 20, 0);
        recorder.use(prepared);
        recorder.activate();
        try {
            for (int i = 0; i < 2; i++) server.tickServer(() -> {
                first.advance();
                second.advance();
                return true;
            });
        } finally {
            recorder.freeze();
        }
        return recorder.result();
    }

    private static void verify(Report report, int firstX, int secondX) {
        if (report.cutoff() != null || report.windows().size() != 2 || report.serviceSubscribers().size() != 2)
            throw new AssertionError("missing service groups or registered subscribers: " + report);
        var managerIds = new HashSet<Integer>();
        var serviceIds = new HashSet<Integer>();
        for (var entry : report.serviceSubscribers().entrySet()) {
            ServiceGroup group = entry.getKey();
            ServiceSubscribers snapshot = entry.getValue();
            if (!managerIds.add(group.managerId()) || !serviceIds.add(group.serviceId())
                    || !group.operation().equals("poll") || !group.serviceType().equals(Billing.class.getName())
                    || !snapshot.complete() || snapshot.observedRecipients() != 1 || snapshot.devices().size() != 1
                    || snapshot.devices().get(0).recipients() != 1
                    || snapshot.devices().get(0).point().x() != (group.managerId() == 1 ? firstX : secondX))
                throw new AssertionError("crossed managers, services or recipients: " + entry);
        }
        for (Window window : report.windows()) {
            var measured = new HashSet<ServiceGroup>();
            for (Work row : window.work()) {
                if (row.serviceGroup() != null && row.nanos() > 0) {
                    if (row.point() != null || row.callerPoint() != null)
                        throw new AssertionError("subscriber acquired the service's execution time");
                    measured.add(row.serviceGroup());
                }
            }
            if (!measured.equals(report.serviceSubscribers().keySet()) || !report.serviceAnchors().isEmpty()
                    || window.work().stream().mapToLong(Work::nanos).sum() != window.elapsedNanos())
                throw new AssertionError("incomplete or overlapping measurements: " + window);
        }
    }
}
