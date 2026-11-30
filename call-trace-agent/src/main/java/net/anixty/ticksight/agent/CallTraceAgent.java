package net.anixty.ticksight.agent;

import java.lang.instrument.Instrumentation;
import java.nio.file.Path;
import java.util.jar.JarFile;

public final class CallTraceAgent {
    private CallTraceAgent() {}

    public static void premain(String options, Instrumentation instrumentation) {
        start(instrumentation);
    }

    public static void agentmain(String options, Instrumentation instrumentation) {
        start(instrumentation);
    }

    private static synchronized void start(Instrumentation instrumentation) {
        try {
            if (!instrumentation.isRetransformClassesSupported()) {
                System.err.println("[TickSight] JVM class retransformation is unavailable");
                return;
            }
            // Keep the first installed version authoritative.
            try {
                Class.forName("net.anixty.ticksight.agent.CallRecorder", false, null);
                return;
            } catch (ClassNotFoundException absent) {
                // The first entry point owns bootstrap initialization.
            }
            var location = CallTraceAgent.class.getProtectionDomain().getCodeSource().getLocation();
            // Minecraft launchers use their own class loaders. Callbacks share a bootstrap class.
            instrumentation.appendToBootstrapClassLoaderSearch(new JarFile(Path.of(location.toURI()).toFile()));
            AgentSession.initialize(instrumentation);
            try {
                Runtime.getRuntime().addShutdownHook(new Thread(CallRecorder::beginJvmShutdown, "TickSight JVM shutdown"));
            } catch (IllegalStateException exiting) {
                CallRecorder.beginJvmShutdown();
            }
        } catch (Exception | LinkageError | InternalError error) {
            System.err.println("[TickSight] The Java agent could not start: " + error);
        }
    }
}
