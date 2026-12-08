package net.anixty.ticksight.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

import fixture.services.ServiceFixture.*;
import java.util.jar.JarFile;

final class SubscriberRegression {
    static void run() throws Exception {
        for (var type : new Class<?>[] {Billing.class, Directory.class, Ticket.class}) {
            if (!SubscriberRegistry.candidate(type))
                throw new AssertionError("candidate missing: " + type);
            try (var in = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
                var c = new ClassNode();
                new ClassReader(in).accept(c, ClassReader.EXPAND_FRAMES);
                SubscriberRegistry.inspect(type, c, 1);
            }
        }
        var bill = new Billing();
        var panel = new Panel();
        var ticket = new Ticket<>(bill.directory, panel.listener);
        bill.directory.live.add(ticket);
        bill.directory.live.add(ticket);
        var hit = SubscriberRegistry.snapshot(bill, 1, 128);
        if (hit == null
                || !hit.complete()
                || hit.recipients().size() != 1
                || hit.recipients().get(0).callback() != panel.listener
                || hit.recipients().get(0).enclosing() != panel
                || panel.changes != 0)
            throw new AssertionError(
                    "expected live unique subscriber without invoking any callback: " + hit);
        if (SubscriberRegistry.snapshot(bill, 1, 1).complete())
            throw new AssertionError("lost truncation");
        bill.directory.live.clear();
        if (!SubscriberRegistry.snapshot(bill, 1, 128).recipients().isEmpty())
            throw new AssertionError("stale registration");
        if (SubscriberRegistry.snapshot(bill, 2, 128) != null)
            throw new AssertionError("stale generation");
    }

    public static void main(String[] args) throws Exception {
        run();
        if (args.length == 0) return;
        try (var j = new JarFile(args[0])) {
            for (int i = 1; i < args.length; i++)
                try (var in = j.getInputStream(j.getJarEntry(args[i] + ".class"))) {
                    var c = new ClassNode();
                    new ClassReader(in).accept(c, ClassReader.EXPAND_FRAMES);
                    System.out.println(
                            c.name
                                    + " "
                                    + SubscriberRules.guards(c)
                                    + " "
                                    + SubscriberRules.tables(c));
                }
        }
    }
}
