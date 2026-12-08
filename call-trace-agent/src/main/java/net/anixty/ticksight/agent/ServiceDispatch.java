package net.anixty.ticksight.agent;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** A manager dispatches the current array element from its own class-indexed service registry. */
final class ServiceDispatch {
    private static final Handle BOOTSTRAP = new Handle(H_INVOKESTATIC, Type.getInternalName(DispatchGate.class),
            "bootstrapService", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;"
                    + "JLjava/lang/invoke/MethodHandle;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/invoke/CallSite;", false);

    static boolean lookup(int access, String desc) {
        return (access & (ACC_STATIC | ACC_NATIVE | ACC_ABSTRACT | ACC_BRIDGE)) == 0
                && desc.startsWith("(Ljava/lang/Class;)L");
    }

    record Registry(String field, String type, String map) {}

    static Set<Registry> registries(ClassNode klass) {
        var result = new HashSet<Registry>();
        for (MethodNode m : klass.methods) {
            if (!lookup(m.access, m.desc)) continue;
            // this.registry.map()[key] supplies a class-indexed table. Only inspect the
            // original JVM instructions; a class resource only nominates a retransformation.
            var start = next(m.instructions.getFirst());
            if (!local(start, ALOAD, 0) || !(after(start) instanceof FieldInsnNode field)
                    || field.getOpcode() != GETFIELD || !field.owner.equals(klass.name)) continue;
            boolean direct = field.desc.equals("Ljava/util/Map;");
            var read = after(field);
            if (!direct && (!(read instanceof MethodInsnNode table) || table.getOpcode() != INVOKEVIRTUAL
                    || !field.desc.equals("L" + table.owner + ";") || !table.desc.equals("()Ljava/util/Map;"))) continue;
            var key = direct ? read : after(read);
            if (!local(key, ALOAD, 1) || !(after(key) instanceof MethodInsnNode get)
                    || get.getOpcode() != INVOKEINTERFACE || !get.owner.equals("java/util/Map")
                    || !get.name.equals("get") || !get.desc.equals("(Ljava/lang/Object;)Ljava/lang/Object;")
                    || !returnsLookup(m, get)) continue;
            if (klass.fields.stream().noneMatch(f -> f.name.equals(field.name) && f.desc.equals(field.desc)
                    && (f.access & (ACC_STATIC | ACC_FINAL)) == ACC_FINAL)) continue;
            if (initializedForManager(klass, field)) {
                if (direct) result.add(new Registry(field.name, "java/util/Map", ""));
                else {
                    var table = (MethodInsnNode)read;
                    result.add(new Registry(field.name, table.owner, table.name));
                }
            }
        }
        return Set.copyOf(result);
    }

    /** A lookup may reject a missing key, but every returned object must be the value read from the table. */
    private static boolean returnsLookup(MethodNode m, MethodInsnNode get) {
        var result = after(get);
        if (result != null && result.getOpcode() == CHECKCAST) result = after(result);
        if (result == null || !m.tryCatchBlocks.isEmpty()) return false;
        if (result.getOpcode() == ARETURN) return after(result) == null;
        int value = slot(result, ASTORE);
        if (value <= 1) return false;
        var read = after(result);
        if (!local(read, ALOAD, value) || !(after(read) instanceof JumpInsnNode guard) || guard.getOpcode() != IFNONNULL)
            return false;
        var success = next(guard.label);
        if (!local(success, ALOAD, value)) return false;
        var ret = after(success);
        if (ret != null && ret.getOpcode() == CHECKCAST) ret = after(ret);
        if (ret == null || ret.getOpcode() != ARETURN || after(ret) != null) return false;
        for (var n = after(guard); n != success; n = after(n)) {
            if (n == null || n instanceof JumpInsnNode || n instanceof TableSwitchInsnNode
                    || n instanceof LookupSwitchInsnNode || n.getOpcode() == ARETURN || slot(n, ASTORE) == value) return false;
        }
        return before(success).getOpcode() == ATHROW;
    }

    private static boolean initializedForManager(ClassNode klass, FieldInsnNode field) {
        boolean found = false;
        for (MethodNode m : klass.methods) {
            for (var n : m.instructions) {
                if (!(n instanceof FieldInsnNode put) || put.getOpcode() != PUTFIELD || !put.owner.equals(klass.name)
                        || !put.name.equals(field.name) || !put.desc.equals(field.desc)) continue;
                if (!m.name.equals("<init>") || !(before(put) instanceof MethodInsnNode init)) return false;
                var owner = before(before(init));
                if (init.getOpcode() == INVOKESTATIC) {
                    if (!Type.getReturnType(init.desc).getDescriptor().equals(field.desc)
                            || Type.getArgumentTypes(init.desc).length != 1 || !local(before(init), ALOAD, 0)) return false;
                } else {
                    if (init.getOpcode() != INVOKESPECIAL || !init.name.equals("<init>") || !init.desc.equals("()V")
                            || !(before(init) instanceof InsnNode dup) || dup.getOpcode() != DUP || !(owner instanceof TypeInsnNode alloc)
                            || alloc.getOpcode() != NEW || !alloc.desc.equals(init.owner)) return false;
                    owner = before(alloc);
                }
                if (!local(owner, ALOAD, 0)) return false;
                for (var x = owner.getNext(); x != put; x = x.getNext()) {
                    if (x instanceof LabelNode) return false;
                }
                found = true;
            }
        }
        return found;
    }

    static boolean wrap(String manager, Set<Registry> registries, MethodNode m, long generation) {
        if (registries.isEmpty() || (m.access & (ACC_STATIC | ACC_BRIDGE)) != 0
                || !m.desc.endsWith(")V") || m.name.startsWith("<") || !m.tryCatchBlocks.isEmpty()
                || m.instructions.size() > 128) return false;
        var parameters = Type.getArgumentTypes(m.desc);
        if (parameters.length > 1 || parameters.length == 1 && parameters[0].getSort() != Type.OBJECT) return false;
        var code = new ArrayList<AbstractInsnNode>();
        for (var n : m.instructions) if (n.getOpcode() >= 0) code.add(n);
        // javac's enhanced-for over an array, optionally following a receiver-field null guard.
        // Require the whole body including the two jump targets. No alternate entry, local
        // reassignment or mismatched element can reach the callback.
        int first = 0;
        if (code.size() > 4 && local(code.get(0), ALOAD, 0)
                && code.get(1) instanceof FieldInsnNode guard && guard.getOpcode() == GETFIELD
                && jump(code.get(2), IFNONNULL, code.get(4)) && code.get(3).getOpcode() == RETURN) first = 4;
        var loop = new ArrayList<>(code.subList(first, code.size()));
        boolean iterator = loop.size() > 2 && method(loop.get(2), "java/util/Map", "values", "()Ljava/util/Collection;");
        int callIndex = iterator ? 13 : 17;
        if (parameters.length == 1) {
            if (loop.size() <= callIndex || !local(loop.get(callIndex), ALOAD, 1)) return false;
            loop.remove(callIndex);
        }
        if (iterator) return wrapIterator(manager, registries, m, generation, loop);
        if (loop.size() != 21) return false;
        if (!local(loop.get(0), ALOAD, 0) || !(loop.get(1) instanceof FieldInsnNode field)
                || field.getOpcode() != GETFIELD || !field.owner.equals(manager)
                || !(loop.get(2) instanceof MethodInsnNode arrayRead) || arrayRead.getOpcode() != INVOKEVIRTUAL
                || !(loop.get(17) instanceof MethodInsnNode callback) || callback.getOpcode() != INVOKEINTERFACE
                || !callback.desc.equals(m.desc) || !arrayRead.desc.equals("()[L" + callback.owner + ";")) return false;
        Registry registry = null;
        for (Registry r : registries) if (r.field.equals(field.name) && r.type.equals(arrayRead.owner)
                && field.desc.equals("L" + r.type + ";")) {
            if (registry != null) return false;
            registry = r;
        }
        if (registry == null) return false;
        int array = slot(loop.get(3), ASTORE), length = slot(loop.get(6), ISTORE),
                index = slot(loop.get(8), ISTORE), service = slot(loop.get(15), ASTORE);
        if (array <= 0 || length <= 0 || index <= 0 || service <= 0 || array == length || array == index
                || array == service || length == index || length == service || index == service) return false;
        if (!local(loop.get(4), ALOAD, array) || loop.get(5).getOpcode() != ARRAYLENGTH
                || loop.get(7).getOpcode() != ICONST_0 || !local(loop.get(9), ILOAD, index)
                || !local(loop.get(10), ILOAD, length) || !jump(loop.get(11), IF_ICMPGE, loop.get(20))
                || !local(loop.get(12), ALOAD, array) || !local(loop.get(13), ILOAD, index)
                || loop.get(14).getOpcode() != AALOAD) return false;
        return instrument(loop, m, manager, registry, field, arrayRead, callback, array, index, service, generation);
    }

    private static boolean instrument(List<AbstractInsnNode> loop, MethodNode m, String manager, Registry registry,
                                      FieldInsnNode field, MethodInsnNode arrayRead, MethodInsnNode callback,
                                      int array, int index, int service, long generation) {
        if (!local(loop.get(16), ALOAD, service) || !(loop.get(18) instanceof IincInsnNode increment)
                || increment.var != index || increment.incr != 1 || !jump(loop.get(19), GOTO, loop.get(9))
                || loop.get(20).getOpcode() != RETURN) return false;
        inject(m, manager, registry, field, arrayRead.name, callback, array, index, generation);
        return true;
    }

    // The same contract can dispatch straight from a type-indexed map's values.
    private static boolean wrapIterator(String manager, Set<Registry> registries, MethodNode m, long generation,
                                        List<AbstractInsnNode> loop) {
        if (loop.size() != 16 || !local(loop.get(0), ALOAD, 0) || !(loop.get(1) instanceof FieldInsnNode field)
                || field.getOpcode() != GETFIELD || !field.owner.equals(manager) || !field.desc.equals("Ljava/util/Map;")
                || !method(loop.get(3), "java/util/Collection", "iterator", "()Ljava/util/Iterator;")) return false;
        var registry = new Registry(field.name, "java/util/Map", "");
        if (!registries.contains(registry)) return false;
        int iterator = slot(loop.get(4), ASTORE), service = slot(loop.get(11), ASTORE);
        if (iterator < 1 || service < 1 || service == iterator || !local(loop.get(5), ALOAD, iterator)
                || !method(loop.get(6), "java/util/Iterator", "hasNext", "()Z")
                || !jump(loop.get(7), IFEQ, loop.get(15)) || !local(loop.get(8), ALOAD, iterator)
                || !method(loop.get(9), "java/util/Iterator", "next", "()Ljava/lang/Object;")
                || !(loop.get(10) instanceof TypeInsnNode cast) || cast.getOpcode() != CHECKCAST
                || !local(loop.get(12), ALOAD, service) || !(loop.get(13) instanceof MethodInsnNode callback)
                || callback.getOpcode() != INVOKEINTERFACE || !callback.owner.equals(cast.desc) || !callback.desc.equals(m.desc)
                || !jump(loop.get(14), GOTO, loop.get(5)) || loop.get(15).getOpcode() != RETURN) return false;
        inject(m, manager, registry, field, "", callback, -1, -1, generation);
        return true;
    }

    private static boolean method(AbstractInsnNode n, String owner, String name, String desc) {
        return n instanceof MethodInsnNode call && call.getOpcode() == INVOKEINTERFACE
                && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc);
    }

    private static void inject(MethodNode m, String manager, Registry registry, FieldInsnNode field, String arrayName,
                               MethodInsnNode callback, int array, int index, long generation) {
        var args = new InsnList();
        args.add(new VarInsnNode(ALOAD, 0));
        if (array >= 0) {
            args.add(new VarInsnNode(ALOAD, array));
            args.add(new VarInsnNode(ILOAD, index));
        } else {
            args.add(new InsnNode(ACONST_NULL));
            args.add(new InsnNode(ICONST_0));
        }
        m.instructions.insertBefore(callback, args);
        var invoke = new Handle(H_INVOKEINTERFACE, callback.owner, callback.name, callback.desc, true);
        var container = new Handle(H_GETFIELD, manager, field.name, field.desc, false);
        m.instructions.set(callback, new InvokeDynamicInsnNode(callback.name,
                "(L" + callback.owner + ";" + callback.desc.substring(1, callback.desc.indexOf(')'))
                        + "L" + manager + ";[L" + callback.owner + ";I)V",
                BOOTSTRAP, generation, invoke, container, registry.map, arrayName));
    }

    private static boolean jump(AbstractInsnNode n, int opcode, AbstractInsnNode target) {
        return n instanceof JumpInsnNode j && j.getOpcode() == opcode && next(j.label) == target;
    }
    private static int slot(AbstractInsnNode n, int opcode) {
        return n instanceof VarInsnNode v && v.getOpcode() == opcode ? v.var : -1;
    }
    private static boolean local(AbstractInsnNode n, int opcode, int var) { return slot(n, opcode) == var; }
    private static AbstractInsnNode after(AbstractInsnNode n) { return n == null ? null : next(n.getNext()); }
    private static AbstractInsnNode before(AbstractInsnNode n) {
        if (n != null) n = n.getPrevious();
        while (n != null && n.getOpcode() < 0) n = n.getPrevious();
        return n;
    }
    private static AbstractInsnNode next(AbstractInsnNode n) {
        while (n != null && n.getOpcode() < 0) n = n.getNext();
        return n;
    }

    record Site(MethodHandle registry, MethodHandle array, MethodHandle map) {
        static Site link(MethodHandles.Lookup caller, MethodHandle registry, Class<?> arrayType,
                         String mapName, String arrayName) {
            Class<?> type = registry.type().returnType();
            if (type == Map.class && mapName.isEmpty() && arrayName.isEmpty()) {
                return new Site(registry.asType(MethodType.methodType(Object.class, Object.class)), null, null);
            }
            if (!java.lang.reflect.Modifier.isFinal(type.getModifiers())) return null;
            try {
                if (!finalInstanceField(type, arrayName, arrayType) || !finalInstanceField(type, mapName, Map.class))
                    return null;
                var lookup = MethodHandles.privateLookupIn(type, caller);
                var signature = MethodType.methodType(Object.class, Object.class);
                // Read the live fields directly. An overridden record accessor may return a
                // filtered array, shared registry, or other synthetic view.
                return new Site(registry.asType(signature), lookup.findGetter(type, arrayName, arrayType).asType(signature),
                        lookup.findGetter(type, mapName, Map.class).asType(signature));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }

        private static boolean finalInstanceField(Class<?> owner, String name, Class<?> type) throws NoSuchFieldException {
            var field = owner.getDeclaredField(name);
            int flags = field.getModifiers();
            return field.getType() == type && java.lang.reflect.Modifier.isFinal(flags)
                    && !java.lang.reflect.Modifier.isStatic(flags);
        }

        boolean contains(Object manager, Object service, Object[] members, int i) throws Throwable {
            if (service == null) return false;
            Object container = (Object) registry.invokeExact(manager);
            if (container == null) return false;
            if (array != null && (members == null || i < 0 || i >= members.length || members[i] != service
                    || (Object) array.invokeExact(container) != members)) return false;
            Object value = map == null ? container : (Object) map.invokeExact(container);
            if (!(value instanceof Map<?, ?> entries)) return false;
            // Never call arbitrary mod collection implementations or invoke equals on a service.
            Class<?> implementation = entries.getClass();
            if (implementation == LinkedHashMap.class) {
                // get() on an access-ordered map changes the manager's iteration order.
                // The linked entry iterator visits live entries without touching that order.
                int visited = 0;
                for (var entry : entries.entrySet()) {
                    if (++visited > 64) break;
                    if (entry.getValue() == service && entry.getKey() instanceof Class<?> key && key.isInstance(service))
                        return true;
                }
                return false;
            }
            if (implementation != IdentityHashMap.class && implementation != HashMap.class) return false;
            for (Class<?> key : KEYS.get(service.getClass())) if (entries.get(key) == service) return true;
            return false;
        }
    }

    private static final ClassValue<List<Class<?>>> KEYS = new ClassValue<>() {
        @Override protected List<Class<?>> computeValue(Class<?> type) {
            var keys = new LinkedHashSet<Class<?>>();
            collect(type, keys);
            return List.copyOf(keys);
        }
    };

    private static void collect(Class<?> type, Set<Class<?>> keys) {
        if (type == null || type == Object.class || !keys.add(type)) return;
        for (Class<?> contract : type.getInterfaces()) collect(contract, keys);
        collect(type.getSuperclass(), keys);
    }
    private ServiceDispatch() {}
}
