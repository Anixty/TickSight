package net.anixty.ticksight.agent;

import java.util.HashSet;
import java.util.Set;
import java.util.jar.JarFile;
import org.objectweb.asm.*;

/** Checks the actual input classes of the Mojang and Intermediary Loom jars without starting Minecraft. */
public final class LocationMappingRegression {
    public static void main(String[] args) throws Exception {
        try (var named = new JarFile(args[0]); var intermediary = new JarFile(args[1])) {
            for (String owner : new String[]{"class_1297", "class_1309", "class_1937", "class_3218", "class_2818",
                    "class_3225", "class_3215", "class_2818$class_5563", "class_3610", "class_4970$class_4971",
                    "class_3222", "class_2248", "class_3193"}) {
                String raw = "net/minecraft/" + owner;
                String canonical = LocationSymbols.type(raw);
                Set<String> expected = hooks(named, canonical), actual = hooks(intermediary, raw);
                if (expected.isEmpty() || !expected.equals(actual))
                    throw new AssertionError("hook mismatch in " + raw + ": " + expected + " versus " + actual);
                System.out.println(raw + " " + expected);
            }
        }
    }

    private static Set<String> hooks(JarFile jar, String owner) throws Exception {
        Class<?> target = LocationMappingRegression.class;
        var transformer = new AgentSession(false, true, 32L << 20).transformer();
        transformer.linkage.prepare(target.getModule());
        byte[] transformed;
        try (var in = jar.getInputStream(jar.getJarEntry(owner + ".class"))) {
            transformed = transformer.transform(target.getModule(), target.getClassLoader(), owner, target, null, in.readAllBytes());
        }
        Set<String> hooks = new HashSet<>();
        if (transformed == null) return hooks;
        new ClassReader(transformed).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override public MethodVisitor visitMethod(int access, String method, String desc, String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override public void visitInvokeDynamicInsn(String site, String descriptor, Handle target, Object... args) {
                        if (!target.getOwner().startsWith("net/anixty/ticksight/agent/") || site.equals("locationExit")) return;
                        // The section-light lambda has generated names in both namespaces.
                        String name = owner.endsWith("ServerChunkCache") || owner.endsWith("class_3215")
                                ? "light" : LocationSymbols.method(method);
                        hooks.add(name + "/" + Type.getArgumentTypes(desc).length + "/" + site);
                    }
                };
            }
        }, 0);
        return hooks;
    }
}
