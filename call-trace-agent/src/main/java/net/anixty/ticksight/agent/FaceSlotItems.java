package net.anixty.ticksight.agent;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Optional item associated with a verified face component. Never invokes a component or item getter. */
final class FaceSlotItems {
    private record Reference(Class<?> owner, String name, String desc) {}
    private static final class State {
        List<Reference> refs = List.of();
        long generation, resolvedGeneration;
        VarHandle factory;
    }
    private static final ClassValue<State> COMPONENTS = new ClassValue<>() {
        @Override protected State computeValue(Class<?> type) { return new State(); }
    };
    private static final ClassValue<Token> TOKENS = new ClassValue<>() {
        @Override protected Token computeValue(Class<?> actual) { return token(actual); }
    };
    private record Token(VarHandle field) {}
    private static final Token NO_TOKEN = new Token(null);
    private FaceSlotItems() {}

    static void inspect(Class<?> type, ClassNode bytes, long generation) {
        var refs = new ArrayList<Reference>();
        String owner = Type.getInternalName(type);
        for (MethodNode m : bytes.methods) {
            if ((m.access & (ACC_PUBLIC | ACC_STATIC | ACC_BRIDGE | ACC_ABSTRACT)) != ACC_PUBLIC
                    || !m.desc.startsWith("()L") || !m.tryCatchBlocks.isEmpty()) continue;
            var start = next(m.instructions.getFirst());
            if (!(start instanceof VarInsnNode v) || v.getOpcode() != ALOAD || v.var != 0) continue;
            var field = next(start.getNext());
            if (!(field instanceof FieldInsnNode f) || f.getOpcode() != GETFIELD || !f.owner.equals(owner)
                    || !m.desc.substring(2).equals(f.desc)) continue;
            var end = next(field.getNext());
            if (end != null && end.getOpcode() == ARETURN && next(end.getNext()) == null) {
                var ref = new Reference(type, f.name, f.desc);
                if (!refs.contains(ref)) refs.add(ref);
            }
        }
        var s = COMPONENTS.get(type);
        s.refs = refs.size() < 32 ? List.copyOf(refs) : List.of();
        s.generation = generation;
        s.resolvedGeneration = 0;
    }
    private static AbstractInsnNode next(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    private static boolean itemLike(Class<?> contract) {
        if (contract.getName().equals("net.minecraft.world.level.ItemLike") || contract.getName().equals("net.minecraft.class_1935"))
            return true;
        for (Class<?> parent : contract.getInterfaces()) if (itemLike(parent)) return true;
        return false;
    }
    private record Signature(String name, String desc, String signature) {}
    private static Class<?> product(Class<?> contract, Class<?> component) throws ReflectiveOperationException {
        if (!contract.isInterface() || !itemLike(contract)) return null;
        var methods = new ArrayList<Signature>();
        if (!FaceSlotHosts.header(contract, new ClassVisitor(ASM9) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ((access & (ACC_PUBLIC | ACC_STATIC | ACC_ABSTRACT)) == (ACC_PUBLIC | ACC_ABSTRACT)
                        && sig != null && desc.startsWith("()L")) methods.add(new Signature(name, desc, sig));
                return null;
            }
        })) return null;
        for (Signature make : methods) {
            if (!make.signature.startsWith("()T") || !make.signature.endsWith(";")) continue;
            String param = make.signature.substring(2);
            for (Signature token : methods) {
                if (!token.desc.equals("()Ljava/lang/Class;") || !token.signature.equals("()Ljava/lang/Class<" + param + ">;")) continue;
                MethodType factory = MethodType.fromMethodDescriptorString(make.desc, contract.getClassLoader());
                Class<?> output = factory.returnType();
                if (!output.isInterface() || !output.isAssignableFrom(component)) continue;
                // Confirm both declarations on the loaded contract. The handles are never invoked.
                var lookup = MethodHandles.privateLookupIn(contract, MethodHandles.lookup());
                lookup.findVirtual(contract, make.name, factory);
                lookup.findVirtual(contract, token.name, MethodType.methodType(Class.class));
                return output;
            }
        }
        return null;
    }

    private static VarHandle resolve(Class<?> component, long generation) throws ReflectiveOperationException {
        VarHandle found = null;
        for (Class<?> c = component; FaceSlotHosts.modClass(c); c = c.getSuperclass()) {
            State s = COMPONENTS.get(c);
            if (s.generation != generation) return null;
            for (Reference ref : s.refs) {
                if (!itemLikeDeclaration(ref.owner, Type.getType(ref.desc).getInternalName(), 0)) continue;
                Class<?> contract = MethodType.fromMethodDescriptorString("()" + ref.desc, ref.owner.getClassLoader()).returnType();
                Class<?> product = product(contract, component);
                if (product == null) continue;
                if (found != null) return null;
                found = MethodHandles.privateLookupIn(ref.owner, MethodHandles.lookup()).findVarHandle(ref.owner, ref.name, contract);
            }
        }
        return found;
    }

    // Avoid resolving unrelated getter signatures (including optional client types) while checking a component.
    private static boolean itemLikeDeclaration(Class<?> source, String name, int depth) {
        if (name.equals("net/minecraft/world/level/ItemLike") || name.equals("net/minecraft/class_1935")) return true;
        if (depth >= 4 || name.startsWith("java/") || name.startsWith("net/minecraft/")) return false;
        boolean[] found = {false};
        FaceSlotHosts.header(source, name, new ClassVisitor(ASM9) {
            @Override public void visit(int version, int access, String owner, String signature, String parent, String[] interfaces) {
                if ((access & ACC_INTERFACE) != 0 && interfaces.length <= 8)
                    for (String contract : interfaces) if (itemLikeDeclaration(source, contract, depth + 1)) {
                        found[0] = true;
                        break;
                    }
            }
        });
        return found[0];
    }

    private static Token token(Class<?> actual) {
        // Inspect only this item's class declarations. Obtain an exact runtime handle to the sole Class field
        // and require final-field semantics even if the original class file and loaded class disagree.
        Token result = null;
        try {
            for (Class<?> c = actual; FaceSlotHosts.modClass(c); c = c.getSuperclass()) {
                var fields = new ArrayList<String>();
                if (!FaceSlotHosts.header(c, new ClassVisitor(ASM9) {
                    @Override public FieldVisitor visitField(int access, String name, String desc, String sig, Object value) {
                        if ((access & ACC_STATIC) == 0 && desc.equals("Ljava/lang/Class;")) fields.add(name);
                        return null;
                    }
                })) return NO_TOKEN;
                if (fields.isEmpty()) continue;
                if (result != null || fields.size() != 1) return NO_TOKEN;
                VarHandle vh = MethodHandles.privateLookupIn(c, MethodHandles.lookup()).findVarHandle(c, fields.get(0), Class.class);
                if (vh.isAccessModeSupported(VarHandle.AccessMode.SET)) return NO_TOKEN;
                result = new Token(vh);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return NO_TOKEN; }
        return result == null ? NO_TOKEN : result;
    }

    static Object current(Object component, long generation) {
        var actual = component.getClass();
        var s = COMPONENTS.get(actual);
        try {
            if (s.resolvedGeneration != generation) {
                s.resolvedGeneration = generation;
                s.factory = null;
                s.factory = resolve(actual, generation);
            }
            if (s.factory == null) return null;
            Object item = s.factory.get(component);
            if (item == null) return null;
            Token proof = TOKENS.get(item.getClass());
            return proof.field != null && proof.field.get(item) == actual ? item : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
    }
}
