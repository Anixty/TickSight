package net.anixty.ticksight.agent;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;

/** An unavailable client signature must never exclude a server handler in the same class. */
public final class SchemaFailureCacheRegression {
    private static final String COMMON = "fixture/schemamods/CommonHandler";
    private static final String EVENT = "fixture/schemamods/event/tick/ServerTick";
    private static final String CLIENT = "net/minecraft/client/gui/screens/Screen";

    private static final class GameLoader extends URLClassLoader {
        int clientRequests;

        GameLoader(Path jar) throws IOException {
            super(new URL[]{jar.toUri().toURL()}, SchemaFailureCacheRegression.class.getClassLoader());
        }

        @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (name.equals(CLIENT.replace('/', '.'))) {
                clientRequests++;
                throw new ClassNotFoundException(name);
            }
            return super.loadClass(name, resolve);
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 2) {
            Path root = Path.of(args[1]);
            Path jar = root.resolve("mod.jar");
            boolean warm = args[0].equals("warm");
            boolean changed = args[0].equals("updated");
            checkClass(root, jar, warm, !changed);
            if (warm) {
                Path alternate = Files.createDirectory(root.resolve("alternate-cache"));
                String file = "ticksight-schema-failures.cache";
                Files.copy(root.resolve(file), alternate.resolve(file));
                checkClass(alternate, root.resolve("other.jar"), false, true);
            }
            return;
        }
        Path root = Files.createTempDirectory("ticksight-schema-cache");
        try {
            Path jar = root.resolve("mod.jar");
            createJar(jar, true);
            Files.copy(jar, root.resolve("other.jar"));
            fork("cold", root);
            fork("warm", root);
            createJar(jar, false);
            fork("updated", root);
        } finally {
            try (var paths = Files.walk(root)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
            }
        }
        System.out.println("Verified schema failure hints across JVMs, isolated mod origins, changed bytes and server hooks");
    }

    private static void checkClass(Path root, Path jar, boolean warm, boolean mixed) throws Exception {
        try (var loader = new GameLoader(jar)) {
            Class<?> type = loader.loadClass(COMMON.replace('/', '.'));
            var session = new AgentSession(false, true, 32L << 20);
            var transformer = session.transformer();
            transformer.limitTo(type);
            transformer.dedicatedServer();
            transformer.readIndexes(root);
            var match = transformer.publishedLocations(type);
            if (match != (mixed ? CallTraceTransformer.Match.UNKNOWN : CallTraceTransformer.Match.USEFUL))
                throw new AssertionError("Wrong selection result for " + jar + ": " + match);
            if ((loader.clientRequests > 0) != (mixed && !warm) || transformer.schemaHintHits() != (warm ? 1 : 0))
                throw new AssertionError("Bad hint reuse for " + jar + ": requests=" + loader.clientRequests
                        + ", hits=" + transformer.schemaHintHits());
            transformer.linkage.prepare(type.getModule());
            byte[] bytes;
            try (var resource = loader.getResourceAsStream(COMMON + ".class")) {
                bytes = resource.readAllBytes();
            }
            byte[] output = transformer.transform(type.getModule(), loader, COMMON, type, type.getProtectionDomain(), bytes);
            if (output == null) throw new AssertionError("Lost the server method in " + jar);
            var node = new ClassNode();
            new ClassReader(output).accept(node, 0);
            var tick = node.methods.stream().filter(method -> method.name.equals("tick")).findFirst().orElseThrow();
            boolean hasHook = false;
            for (var instruction : tick.instructions) {
                if (instruction instanceof InvokeDynamicInsnNode call && call.bsm.getOwner().equals("net/anixty/ticksight/agent/CaptureGate"))
                    hasHook = true;
            }
            if (!hasHook) throw new AssertionError("Server method lost its location hook");
            transformer.flushCache();
        }
    }

    private static void fork(String mode, Path root) throws Exception {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var process = new ProcessBuilder(java, "-Xverify:all", "-Xmx64m", "-cp", System.getProperty("java.class.path"),
                SchemaFailureCacheRegression.class.getName(), mode, root.toString()).inheritIO().start();
        try {
            if (!process.waitFor(30, TimeUnit.SECONDS) || process.exitValue() != 0)
                throw new AssertionError("Schema cache regression failed: " + mode);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static void createJar(Path jar, boolean mixed) throws IOException {
        try (var out = new JarOutputStream(Files.newOutputStream(jar))) {
            var event = new ClassWriter(0);
            event.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, EVENT, null, "java/lang/Object", null);
            writeClass(out, EVENT, event);
            var handler = new ClassWriter(0);
            handler.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, COMMON, null, "java/lang/Object", null);
            var tick = handler.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "tick", "(L" + EVENT + ";)V", null, null);
            tick.visitCode();
            tick.visitInsn(Opcodes.RETURN);
            tick.visitMaxs(0, 1);
            tick.visitEnd();
            if (mixed) handler.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_NATIVE, "screen", "()L" + CLIENT + ";", null, null).visitEnd();
            writeClass(out, COMMON, handler);
        }
    }

    private static void writeClass(JarOutputStream out, String name, ClassWriter writer) throws IOException {
        writer.visitEnd();
        out.putNextEntry(new JarEntry(name + ".class"));
        out.write(writer.toByteArray());
        out.closeEntry();
    }
}
