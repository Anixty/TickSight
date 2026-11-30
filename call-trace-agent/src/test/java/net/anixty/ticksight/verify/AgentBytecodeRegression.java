package net.anixty.ticksight.verify;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.InvocationTargetException;
import java.security.ProtectionDomain;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import net.anixty.ticksight.agent.CallRecorder;
import net.anixty.ticksight.agent.AgentWork;
import net.anixty.ticksight.agent.LocationRecorder;
import net.anixty.ticksight.agent.PreparedAgent;
import org.objectweb.asm.*;
import static org.objectweb.asm.Opcodes.*;

/** Forked with the packaged bootstrap agent and the JVM verifier enabled. */
public final class AgentBytecodeRegression {
    private static Instrumentation jvm;
    public static void premain(String ignored, Instrumentation instrumentation) { jvm = instrumentation; }

    private static final class Loader extends ClassLoader {
        final String policy;
        Loader(String policy) { this.policy = policy; }
        @Override protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.equals("net.anixty.ticksight.agent.CaptureGate") || policy.equals("normal"))
                return super.loadClass(name, resolve);
            if (policy.equals("hidden")) throw new ClassNotFoundException(name);
            Class<?> copy = findLoadedClass(name);
            if (copy == null) {
                try (var in = getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (in == null) throw new ClassNotFoundException(name);
                    byte[] bytes = in.readAllBytes();
                    copy = defineClass(name, bytes, 0, bytes.length);
                } catch (IOException error) { throw new ClassNotFoundException(name, error); }
            }
            if (resolve) resolveClass(copy);
            return copy;
        }
        Class<?> define(ClassWriter writer) {
            writer.visitEnd();
            byte[] bytes = writer.toByteArray();
            return defineClass(null, bytes, 0, bytes.length);
        }
    }

    private static ClassWriter type(String owner) {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(V17, ACC_PUBLIC, owner, null, "java/lang/Object", null);
        var init = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(RETURN);
        end(init);
        return writer;
    }

    private static void end(MethodVisitor method) { method.visitMaxs(0, 0); method.visitEnd(); }

    private static Class<?> flow(Loader loader) {
        var writer = type("fixture/verified/Flow");
        var ctor = writer.visitMethod(ACC_PUBLIC, "<init>", "(I)V", null, null);
        Label initialize = new Label(), before = new Label();
        ctor.visitCode();
        ctor.visitJumpInsn(GOTO, before);
        ctor.visitLabel(initialize);
        ctor.visitFrame(F_SAME, 0, null, 0, null);
        ctor.visitVarInsn(ALOAD, 0);
        ctor.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        ctor.visitInsn(RETURN);
        ctor.visitLabel(before);
        ctor.visitFrame(F_SAME, 0, null, 0, null);
        ctor.visitVarInsn(ILOAD, 1);
        ctor.visitJumpInsn(IFNE, initialize);
        ctor.visitInsn(ACONST_NULL);
        ctor.visitInsn(ATHROW);
        end(ctor);
        var method = writer.visitMethod(ACC_PUBLIC, "value", "()I", null, null);
        method.visitCode(); method.visitIntInsn(BIPUSH, 37); method.visitInsn(IRETURN); end(method);
        return loader.define(writer);
    }

    private static Class<?> server(Loader loader) {
        var writer = type("net/minecraft/server/MinecraftServer");
        var method = writer.visitMethod(ACC_PUBLIC, "method_3748", "(Ljava/util/function/BooleanSupplier;)V", null, null);
        method.visitCode();
        method.visitVarInsn(ALOAD, 1);
        method.visitMethodInsn(INVOKEINTERFACE, "java/util/function/BooleanSupplier", "getAsBoolean", "()Z", true);
        method.visitInsn(POP); method.visitInsn(RETURN); end(method);
        return loader.define(writer);
    }

    private static Class<?> entity(Loader loader) {
        var writer = type("net/minecraft/class_1297");
        var method = writer.visitMethod(ACC_PUBLIC, "method_5784", "(Lnet/minecraft/class_1313;Lnet/minecraft/class_243;)V", null, null);
        method.visitCode();
        method.visitVarInsn(ALOAD, 2);
        method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Object", "getClass", "()Ljava/lang/Class;", false);
        method.visitInsn(POP); method.visitInsn(RETURN); end(method);
        return loader.define(writer);
    }

    private static Class<?> capability(Loader loader) {
        String owner = "net/neoforged/neoforge/capabilities/BlockCapability";
        var writer = type(owner);
        for (boolean chop : new boolean[]{false, true}) {
            String args = "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;" + (chop ? "I" : "") + ")";
            var method = writer.visitMethod(ACC_PUBLIC, "getCapability", args + "Ljava/lang/Object;", null, null);
            method.visitCode();
            method.visitVarInsn(ALOAD, 2);
            if (chop) {
                Label ret = new Label();
                method.visitJumpInsn(GOTO, ret); method.visitLabel(ret);
                method.visitFrame(F_FULL, 2, new Object[]{owner, "net/minecraft/world/level/Level"},
                        1, new Object[]{"net/minecraft/core/BlockPos"});
            } else {
                method.visitInsn(ICONST_0); method.visitVarInsn(ISTORE, 2);
            }
            method.visitInsn(ARETURN); end(method);
        }
        String[] details = {"net/minecraft/world/level/block/state/BlockState", "net/minecraft/world/level/block/entity/BlockEntity"};
        String desc = "(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;L" + details[0]
                + ";L" + details[1] + ";Ljava/lang/Object;)Ljava/lang/Object;";
        var full = writer.visitMethod(ACC_PUBLIC, "getCapability", desc, null, null);
        full.visitCode();
        for (int i = 0; i < details.length; i++) {
            full.visitTypeInsn(NEW, details[i]); full.visitInsn(DUP);
            full.visitMethodInsn(INVOKESPECIAL, details[i], "<init>", "()V", false);
            full.visitVarInsn(ASTORE, 3 + i);
        }
        full.visitVarInsn(ALOAD, 2); full.visitInsn(ARETURN); end(full);
        return loader.define(writer);
    }

    private static int sites(byte[] bytes) {
        int[] count = {0};
        new ClassReader(bytes).accept(new ClassVisitor(ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                return new MethodVisitor(ASM9) {
                    @Override public void visitInvokeDynamicInsn(String name, String desc, Handle bootstrap, Object... args) {
                        if (bootstrap.getOwner().startsWith("net/anixty/ticksight/agent/")) count[0]++;
                    }
                    @Override public void visitMethodInsn(int op, String owner, String name, String desc, boolean itf) {
                        if (owner.startsWith("net/anixty/ticksight/agent/")) count[0]++;
                    }
                };
            }
        }, 0);
        return count[0];
    }

    private static Class<?> lateEndpoint(Loader loader, String name, boolean eventHandler) {
        var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        String parent = "net/minecraft/core/BlockPos";
        writer.visit(V17, ACC_PUBLIC, "fixture/verified/" + name, null, parent, null);
        var init = writer.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode(); init.visitVarInsn(ALOAD, 0);
        init.visitMethodInsn(INVOKESPECIAL, parent, "<init>", "()V", false);
        init.visitInsn(RETURN); end(init);
        var method = writer.visitMethod(ACC_PUBLIC, "getEnergyStored", "()I", null, null);
        method.visitCode(); method.visitIntInsn(BIPUSH, 37); method.visitInsn(IRETURN); end(method);
        if (eventHandler) {
            var event = writer.visitMethod(ACC_PUBLIC | ACC_STATIC, "onTick", "(Lfixture/event/tick/Notice;)V", null, null);
            event.visitCode(); event.visitInsn(RETURN); end(event);
        }
        return loader.define(writer);
    }

    public static void main(String[] args) throws Exception {
        boolean calls = !args[0].equals("locations"), locations = !args[0].equals("calls");
        Loader game = new Loader("normal");
        Class<?> normal = flow(game), hidden = flow(new Loader("hidden")), shadow = flow(new Loader("shadow"));
        Object server = server(game).getConstructor().newInstance();
        Class<?> mover = game.define(type("net/minecraft/class_1313")), vec = game.define(type("net/minecraft/class_243"));
        Object entity = entity(game).getConstructor().newInstance();
        Object vector = vec.getConstructor().newInstance();
        Class<?> levelType = game.define(type("net/minecraft/world/level/Level"));
        Class<?> posType = game.define(type("net/minecraft/core/BlockPos"));
        Class<?> stateType = game.define(type("net/minecraft/world/level/block/state/BlockState"));
        Class<?> blockEntityType = game.define(type("net/minecraft/world/level/block/entity/BlockEntity"));
        Object level = levelType.getConstructor().newInstance(), pos = posType.getConstructor().newInstance();
        Object cap = capability(game).getConstructor().newInstance();
        var simple = cap.getClass().getMethod("getCapability", levelType, posType);
        var chop = cap.getClass().getMethod("getCapability", levelType, posType, int.class);
        var full = cap.getClass().getMethod("getCapability", levelType, posType, stateType, blockEntityType, Object.class);
        var move = entity.getClass().getMethod("method_5784", mover, vec);
        int[] moves = {0}, lookups = {0}, resolved = {0};
        Runnable work = () -> {
            try {
                require(simple.invoke(cap, level, pos) == pos && chop.invoke(cap, level, pos, 0) == pos, "lookup return changed");
                require(full.invoke(cap, level, pos, null, null, "north") == pos, "full lookup return changed");
                move.invoke(entity, null, vector);
                try { move.invoke(entity, null, null); throw new AssertionError("exception swallowed"); }
                catch (InvocationTargetException expected) { require(expected.getCause() instanceof NullPointerException, "wrong throwable"); }
                for (Class<?> target : List.of(normal, hidden, shadow)) {
                    Object value = target.getMethod("value").invoke(target.getConstructor(int.class).newInstance(1));
                    require(value.equals(37), "class loader or constructor changed program behavior");
                }
            } catch (ReflectiveOperationException error) { throw new AssertionError(error); }
        };
        work.run();
        game.define(type("fixture/event/tick/Notice"));
        Object handlerEndpoint = lateEndpoint(game, "HandlerEndpoint", true).getConstructor().newInstance();
        var prepared = new PreparedAgent(calls, locations, 32L << 20);
        var schedule = new AgentWork(10_000_000L, (stage, status, processed, total) -> {}, null);
        LiveRestoreBudgetProof.withTickGrants(schedule, () -> prepared.install(server.getClass(), schedule));
        work.run(); // Prepared idle must also link successfully on the first call.
        if (calls) {
            var recorder = new CallRecorder(1_000_000_000L, -1, 2_000_000_000L, 32L << 20, 0);
            recorder.use(prepared); recorder.activate(); recorder.beginServerTick(1);
            require(recorder.beginTarget(1, 1), "missing call target"); work.run();
            recorder.endTarget(); recorder.endServerTick();
            recorder.beginServerTick(new CallRecorder.Limits(1_000_000_000L, 0, 2_000_000_000L, 32L << 20, 0));
            require(recorder.beginTarget(1, 2), "new call limits lost the existing target"); work.run();
            recorder.endTarget(); recorder.endServerTick();
            long retained = recorder.reservedBytes();
            recorder.beginServerTick(new CallRecorder.Limits(1_000_000_000L, 0, 2_000_000_000L, retained - 1, 0));
            var stop = recorder.stopInformation();
            require(stop != null && stop.reason().equals("memory") && stop.limit() == retained - 1
                    && stop.reservedBytes() == retained, "lower live budget discarded previous reservations");
            recorder.freeze(); prepared.finishCapture();
            var report = recorder.result();
            var ticks = report.targets().get(1);
            require(ticks.size() == 2 && ticks.get(0).calls().stream().noneMatch(call -> call.untracedCalls() > 0)
                    && ticks.get(1).calls().stream().anyMatch(call -> call.untracedCalls() > 0),
                    "live repeat limit was not applied at the next tick");
            require(report.skippedClasses() >= 2 && report.skippedMethods() > 0, "omitted loader/method coverage");
            require(report.methods().stream().anyMatch(m -> m.className().equals(normal.getName()) && m.name().equals("value")),
                    "constructor rejection lost its valid sibling");
        }
        if (locations) {
            var recorder = new LocationRecorder(new LocationRecorder.Bridge() {
                public boolean isServer(Object candidate) { return candidate == server; }
                public LocationRecorder.Point locate(int kind, Object receiver, Object first, Object second, Object world) {
                    if (kind == LocationRecorder.ENTITY_OPERATION && receiver == entity) moves[0]++;
                    if (kind == LocationRecorder.CAPABILITY && first == level && second == pos) lookups[0]++;
                    return null;
                }
                public LocationRecorder.Point receiver(Object target) { return null; }
                public LocationRecorder.Point locateLookup(int kind, Object receiver, Object first, Object second,
                                                          Object state, Object blockEntity, Object context, Object world) {
                    if (stateType.isInstance(state) && blockEntityType.isInstance(blockEntity) && "north".equals(context))
                        resolved[0]++;
                    return locate(kind, receiver, first, second, world);
                }
                public void tickStarted(int n, long millis, long nanos) { }
                public void tickEnded() { }
            }, 2_000_000_000L, 32L << 20, 0);
            recorder.use(prepared); recorder.activate();
            var tick = server.getClass().getMethod("method_3748", BooleanSupplier.class);
            tick.invoke(server, (BooleanSupplier) () -> { work.run(); return true; });
            recorder.freeze(); prepared.finishCapture();
            require(moves[0] == 2 && lookups[0] == 3 && resolved[0] == 1 && recorder.result().cutoff() == null,
                    "missing spatial hook or typed lookup details");
        }
        RetainedCaptureProof.run(jvm, prepared, schedule, calls, locations, server, level, cap, simple, handlerEndpoint,
                name -> lateEndpoint(game, name, false), AgentBytecodeRegression::sites);
        List<Class<?>> targets = List.of(normal, hidden, shadow, server.getClass(), entity.getClass(), cap.getClass());
        Map<Class<?>, Integer> installed = new IdentityHashMap<>(), restored = new IdentityHashMap<>();
        var audit = new ClassFileTransformer() {
            boolean restoring;
            @Override public byte[] transform(Module module, ClassLoader loader, String name, Class<?> type,
                                              ProtectionDomain domain, byte[] bytes) {
                if (type != null && targets.contains(type)) (restoring ? restored : installed).put(type, sites(bytes));
                return null;
            }
        };
        jvm.addTransformer(audit, true);
        try {
            jvm.retransformClasses(targets.toArray(Class<?>[]::new));
            require(installed.get(hidden) == 0 && installed.get(shadow) == 0, "isolated loader received an agent hook");
            require(installed.get(cap.getClass()) > 0 && installed.get(entity.getClass()) > 0, "missing physical transformation");
            audit.restoring = true;
            LiveRestoreBudgetProof.withTickGrants(schedule, prepared::restore);
            for (var entry : installed.entrySet()) if (entry.getValue() > 0)
                require(Integer.valueOf(0).equals(restored.get(entry.getKey())), "missing clean restore of " + entry.getKey());
        } finally { jvm.removeTransformer(audit); }
        work.run();
        if (locations && !calls) LiveRestoreBudgetProof.run(jvm, server.getClass(), entity.getClass(), AgentBytecodeRegression::sites);
        StartupPreparationProof.run(jvm, calls, locations, server, entity.getClass(), AgentBytecodeRegression::sites);
        System.out.println("Verified return slots, normal and exceptional execution, isolated loaders and physical restore: " + args[0]);
    }

    private static void require(boolean pass, String reason) { if (!pass) throw new AssertionError(reason); }
}
