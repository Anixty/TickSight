package net.anixty.ticksight.agent;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/** Delivers successful whole-tick boundaries while the profiling transformer is being changed. */
public final class TickCompletion implements ClassFileTransformer {
    private static final String HOOK = "net/anixty/ticksight/agent/TickCompletion";
    private static volatile TickCompletion active;

    private final Class<?> serverClass;
    private final ClassFileTransformer registeredTransformer = AgentWork.measured(this);
    private final AgentWork work;
    private final long generation;
    private boolean registered;
    private volatile boolean accepting;
    private boolean written;

    TickCompletion(Class<?> serverClass, AgentWork work, long generation) {
        this.serverClass = serverClass;
        this.work = work;
        this.generation = generation;
    }

    Class<?> serverClass() { return serverClass; }

    void install(Instrumentation instrumentation, AgentWork.Stage stage, BooleanSupplier cancelled) throws Exception {
        AgentSession.checkJvmRunning();
        instrumentation.addTransformer(registeredTransformer, true);
        registered = true;
        long started = stage.beforeBoundary(cancelled);
        boolean installed = false;
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException("TickSight tick completion installation cancelled");
            accepting = true;
            AgentSession.retransform(instrumentation, stage, serverClass);
            AgentSession.checkJvmRunning();
            if (!written()) throw new IllegalStateException("The runtime has no supported server tick completion method");
            active = this;
            work.boundaryInstalled();
            installed = true;
        } finally {
            stage.after(started, 1, installed);
        }
    }

    private synchronized boolean written() { return written; }

    synchronized boolean needsRestore() {
        // If no callback delivered bytes yet, close publication before deciding
        // that it is safe to unregister without taking a restoration grant.
        if (written) return true;
        accepting = false;
        return false;
    }

    void restore(Instrumentation instrumentation, AgentWork.Stage stage) throws Exception {
        synchronized (this) { accepting = false; }
        if (registered) {
            if (!instrumentation.removeTransformer(registeredTransformer))
                throw new IllegalStateException("Could not unregister the TickSight tick completion transformer");
            registered = false;
        }
        try {
            if (written()) {
                AgentSession.retransform(instrumentation, stage, serverClass);
                synchronized (this) { written = false; }
            }
        } finally {
            if (active == this) active = null;
        }
    }

    public static void completed(Object server, long generation) {
        TickCompletion tick = active;
        if (tick != null && tick.generation == generation) tick.work.completedTick(server);
    }

    @Override
    public byte[] transform(Module module, ClassLoader loader, String name, Class<?> redefining,
                            ProtectionDomain domain, byte[] bytes) {
        if (redefining != serverClass || !accepting || AgentSession.jvmShuttingDown()) return null;
        var reader = new ClassReader(bytes);
        var writer = new ClassWriter(reader, ClassWriter.COMPUTE_MAXS);
        boolean[] found = {false};
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                MethodVisitor output = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!"tickServer".equals(LocationSymbols.method(name))
                        || !"(Ljava/util/function/BooleanSupplier;)V".equals(descriptor)) return output;
                return new MethodVisitor(Opcodes.ASM9, output) {
                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitLdcInsn(generation);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, HOOK, "completed", "(Ljava/lang/Object;J)V", false);
                            found[0] = true;
                        }
                        super.visitInsn(opcode);
                    }
                };
            }
        }, 0);
        if (!found[0]) return null;
        byte[] transformed = writer.toByteArray();
        synchronized (this) {
            if (!accepting || AgentSession.jvmShuttingDown()) return null;
            written = true;
            return transformed;
        }
    }
}
