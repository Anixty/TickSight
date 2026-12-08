package net.anixty.ticksight.agent;

import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.ClassNode;

/** Match actual javac loops without depending on a mod or game runtime. */
final class EntityDispatchRegression {
    static final class Participant { int calls; }
    static final class Fixture {
        static final List<Participant> members = new ArrayList<>();
        static final List<WeakReference<Participant>> references = new ArrayList<>();
        static Participant unrelated;
        static void apply(Participant p) { p.calls++; }
        static void direct(Object world) { for (Participant p : members) apply(p); }
        static void weak(Object world) {
            for (WeakReference<Participant> ref : references) {
                var entity = ref.get();
                if (entity == null || entity.calls < 0) continue;
                apply(entity);
            }
        }
        static void reassignment(Object world) {
            for (Participant p : members) {
                if (p.calls == 7) p = unrelated;
                apply(p);
            }
        }
        static void incidental(Object world) { for (Participant ignored : members) apply(unrelated); }
        static void unrelatedWorld(Object world) {
            world = null;
            for (Participant p : members) apply(p);
        }
        static void afterLoop(Object world) {
            Participant last = null;
            for (Participant p : members) last = p;
            apply(last);
        }
    }

    static void run() throws Exception {
        try (InputStream input = Fixture.class.getResourceAsStream("EntityDispatchRegression$Fixture.class")) {
            var klass = new ClassNode();
            new ClassReader(input).accept(klass, 0);
            for (var m : klass.methods) {
                if (!m.desc.equals("(Ljava/lang/Object;)V")) continue;
                if (!EntityDispatchLoop.sites(m).isEmpty()) throw new AssertionError("an untyped world was accepted");
                m.desc = "(Lnet/minecraft/world/level/Level;)V";
                int expected = m.name.equals("direct") || m.name.equals("weak") ? 1 : 0;
                var sites = EntityDispatchLoop.sites(m);
                if (sites.size() != expected) throw new AssertionError(m.name);
                m.desc = "(Ljava/lang/Object;)V";
                EntityDispatchLoop.wrap(m, sites, Long.MIN_VALUE);
            }
            // Execute the emitted invokedynamic instruction, including the additional world argument.
            var out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            klass.accept(out);
            var test = MethodHandles.lookup().defineHiddenClass(out.toByteArray(), true, MethodHandles.Lookup.ClassOption.NESTMATE);
            try {
                var participant = new Participant();
                @SuppressWarnings("unchecked")
                var members = (List<Participant>)test.findStaticGetter(test.lookupClass(), "members", List.class).invoke();
                members.add(participant);
                var type = MethodType.methodType(void.class, Object.class);
                test.findStatic(test.lookupClass(), "direct", type).invokeExact((Object)null);
                if (participant.calls != 1) throw new AssertionError("wrapped loop changed the dispatch");
            } catch (Throwable t) { throw new AssertionError(t); }
        }
        blockContact();
        var type = MethodType.methodType(void.class, Participant.class);
        var target = MethodHandles.lookup().findStatic(Fixture.class, "apply", type);
        var wrapped = DispatchGate.bootstrapEntityDispatch(MethodHandles.lookup(), "apply",
                type.appendParameterTypes(Object.class), Long.MIN_VALUE, target, "fixture#apply").dynamicInvoker();
        var p = new Participant();
        try {
            wrapped.invokeExact(p, (Object) null);
            try {
                wrapped.invokeExact((Participant) null, (Object) null);
                throw new AssertionError("exception swallowed");
            } catch (NullPointerException expected) { }
        } catch (Throwable t) {
            throw new AssertionError(t);
        }
        if (p.calls != 1) throw new AssertionError("idle target did not execute exactly once");
    }

    private static void blockContact() {
        String signature = "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
                + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;)V";
        var m = new MethodNode(Opcodes.ACC_PROTECTED, "entityInside", signature, null, null);
        m.instructions.add(new InsnNode(Opcodes.RETURN));
        if (BlockContact.handlesContact(m) || BlockContact.modBlock(Fixture.class)
                || BlockContact.candidate(Opcodes.ACC_STATIC, m.name, m.desc)
                || BlockContact.candidate(Opcodes.ACC_PUBLIC, m.name, "(Ljava/lang/Object;)V"))
            throw new AssertionError("unproven block contact qualified");
        m.instructions.insertBefore(m.instructions.getLast(), new MethodInsnNode(Opcodes.INVOKESTATIC,
                "java/lang/System", "nanoTime", "()J", false));
        m.instructions.insertBefore(m.instructions.getLast(), new InsnNode(Opcodes.POP2));
        if (!BlockContact.handlesContact(m) || !BlockContact.candidate(m.access, "m_7892_", signature)
                || !BlockContact.candidate(m.access, "method_9548", "(Lnet/minecraft/class_2680;Lnet/minecraft/class_1937;"
                    + "Lnet/minecraft/class_2338;Lnet/minecraft/class_1297;)V"))
            throw new AssertionError("mapped block contact did not match");
    }
}
