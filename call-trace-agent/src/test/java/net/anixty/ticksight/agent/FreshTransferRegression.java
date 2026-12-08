package net.anixty.ticksight.agent;

import net.neoforged.neoforge.energy.IEnergyStorage;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.lang.invoke.*;

/** The fresh-object signal comes only from a successfully initialized forwarding object. */
public final class FreshTransferRegression {
    public static final class Forwarder implements IEnergyStorage {
        private final IEnergyStorage endpoint;
        private final boolean accept;

        public Forwarder(IEnergyStorage endpoint, boolean accept) {
            this.endpoint = endpoint;
            this.accept = accept;
        }

        public int receiveEnergy(int amount, boolean simulate) {
            return accept ? endpoint.receiveEnergy(amount, simulate) : 0;
        }
    }

    public static final class Alien implements IEnergyStorage {
        private final IEnergyStorage endpoint;

        public Alien(IEnergyStorage endpoint) {
            this.endpoint = endpoint;
        }

        public int receiveEnergy(int amount, boolean simulate) {
            return endpoint.receiveEnergy(amount + 1, simulate);
        }
    }

    private static Object observed;

    public static long enter(
            long gen, int kind, Object receiver, Object expected, Object unused, String operation) {
        if (gen != 3 || kind != LocationRecorder.FRESH_TRANSFER || receiver.getClass() != expected)
            throw new AssertionError("constructor capture");
        observed = receiver;
        return 0;
    }

    public static CallSite bootstrap(MethodHandles.Lookup caller, String name, MethodType type)
            throws Exception {
        return new ConstantCallSite(
                MethodHandles.lookup().findStatic(FreshTransferRegression.class, "enter", type));
    }

    private static ClassNode read(Class<?> type) throws Exception {
        var c = new ClassNode();
        try (var in = type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
            new ClassReader(in).accept(c, ClassReader.EXPAND_FRAMES);
        }
        return c;
    }

    static void run() throws Exception {
        var c = read(Forwarder.class);
        var operations = FreshTransfer.operations(c);
        if (!operations.contains("receiveEnergy(IZ)I")
                || operations.size() != 2
                || !FreshTransfer.operations(read(Alien.class)).isEmpty())
            throw new AssertionError("bad forwarding contract");
        var ctor =
                c.methods.stream().filter(m -> m.name.equals("<init>")).findFirst().orElseThrow();
        var gate =
                new Handle(
                        Opcodes.H_INVOKESTATIC,
                        Type.getInternalName(FreshTransferRegression.class),
                        "bootstrap",
                        "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;",
                        false);
        FreshTransfer.markReturn(ctor, c.name, 3, gate);
        var cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        c.accept(cw);
        var bytes = cw.toByteArray();
        Class<?> type =
                new ClassLoader(Forwarder.class.getClassLoader()) {
                    Class<?> define() {
                        return defineClass(Forwarder.class.getName(), bytes, 0, bytes.length);
                    }
                }.define();
        var cons = type.getConstructor(IEnergyStorage.class, boolean.class);
        IEnergyStorage endpoint = (amount, simulate) -> simulate ? amount : -amount;
        var first = (IEnergyStorage) cons.newInstance(endpoint, true);
        if (observed != first || first.receiveEnergy(4, true) != 4)
            throw new AssertionError("forwarding changed");
        var second = (IEnergyStorage) cons.newInstance(endpoint, false);
        if (observed != second || first == second || second.receiveEnergy(4, true) != 0)
            throw new AssertionError("identity/guard changed");
    }
}
