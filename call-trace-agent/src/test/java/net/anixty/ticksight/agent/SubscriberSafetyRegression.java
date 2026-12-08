package net.anixty.ticksight.agent;

import fixture.services.ServiceFixture;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/** Misleading notification sources and repeated preparation of already loaded classes. */
final class SubscriberSafetyRegression {
    static void run() throws Exception {
        var klass = new ClassNode();
        Class<?> service = ServiceFixture.Billing.class;
        try (var in = service.getResourceAsStream("/" + Type.getInternalName(service) + ".class")) {
            new ClassReader(in).accept(klass, ClassReader.EXPAND_FRAMES);
        }
        if (SubscriberRules.guards(klass).size() != 1) throw new AssertionError("positive control");
        for (var method : klass.methods) {
            if (!method.name.equals("inform")) continue;
            for (var n : method.instructions)
                if (n instanceof FieldInsnNode f) f.name = "otherDirectory";
        }
        if (!SubscriberRules.guards(klass).isEmpty())
            throw new AssertionError("unrelated directory accepted");

        var loader = new Inventory();
        var classes = new ArrayList<Class<?>>();
        for (int i = 0; i < 512; i++) classes.add(loader.emptyClass(i));
        for (var type : classes)
            if (SubscriberRegistry.candidate(type)) throw new AssertionError("empty class");
        int coldReads = loader.reads;
        if (coldReads != classes.size())
            throw new AssertionError("unexpected cold scan: " + coldReads);
        for (var type : classes) SubscriberRegistry.candidate(type);
        if (loader.reads != coldReads) throw new AssertionError("warm scan reread class resources");
    }

    private static final class Inventory extends ClassLoader {
        private final Map<String, byte[]> resources = new HashMap<>();
        int reads;

        Class<?> emptyClass(int id) {
            String name = "fixture/scan/Unused" + id;
            var writer = new ClassWriter(0);
            writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name, null, "java/lang/Object", null);
            writer.visitEnd();
            byte[] bytes = writer.toByteArray();
            resources.put(name + ".class", bytes);
            return defineClass(name.replace('/', '.'), bytes, 0, bytes.length);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            byte[] bytes = resources.get(name);
            if (bytes == null) return super.getResourceAsStream(name);
            reads++;
            return new ByteArrayInputStream(bytes);
        }
    }
}
