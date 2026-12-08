package net.anixty.ticksight.agent;

import static org.objectweb.asm.Opcodes.*;

import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.util.*;

/** A bounded snapshot of the registry responsible for the current service's guarded work. */
final class SubscriberRegistry {
    record Recipient(Object callback, Object enclosing) {}

    record Snapshot(List<Recipient> recipients, boolean complete) {}

    private record Schema(
            long generation,
            List<SubscriberRules.Guard> guards,
            SubscriberRules.Tables tables,
            Map<SubscriberRules.Field, FaceSlotHosts.Slot> slots) {}

    private static final class State {
        volatile Schema schema;
        volatile int headerKinds = -1;
    }

    private static final ClassValue<State> STATES =
            new ClassValue<>() {
                @Override
                protected State computeValue(Class<?> type) {
                    return new State();
                }
            };

    private static final class Header extends ClassVisitor {
        static final int SERVICE = 1, DIRECTORY = 2, TICKET = 4;
        boolean objectField, registryField, table, getter, bool, collection, notify, guarded;

        Header() {
            super(ASM9);
        }

        int kinds() {
            int kinds = 0;
            if (guarded && notify && registryField) kinds |= SERVICE;
            if (bool && table && collection) kinds |= DIRECTORY;
            if (getter && objectField && registryField) kinds |= TICKET;
            return kinds;
        }

        @Override
        public FieldVisitor visitField(int a, String n, String d, String s, Object v) {
            if ((a & (ACC_FINAL | ACC_STATIC)) == ACC_FINAL) {
                objectField |= d.equals("Ljava/lang/Object;");
                registryField |=
                        d.startsWith("L")
                                && !d.startsWith("Ljava/")
                                && !d.startsWith("Lnet/minecraft/");
                table |=
                        d.startsWith("Ljava/util/")
                                || d.equals("L" + SubscriberRules.MULTIMAP + ";");
            }
            return null;
        }

        @Override
        public MethodVisitor visitMethod(int a, String n, String d, String s, String[] e) {
            if (!n.startsWith("<")
                    && (a & (ACC_ABSTRACT | ACC_NATIVE | ACC_STATIC | ACC_BRIDGE)) == 0) {
                getter |= d.equals("()Ljava/lang/Object;");
                bool |= d.equals("()Z");
                collection |=
                        d.endsWith(")Ljava/util/Collection;")
                                || d.endsWith(")Ljava/util/Set;")
                                || d.endsWith(")Ljava/util/List;");
                notify |= (a & ACC_PRIVATE) != 0 && !d.startsWith("()") && d.endsWith(")V");
                guarded |= (a & ACC_PRIVATE) != 0 && d.equals("()V");
            }
            return null;
        }
    }

    // Other matchers already inspect the header for many loaded classes. Reuse that traversal
    // for nomination; only the bytes delivered by the JVM may publish an attribution schema.
    static ClassVisitor observeHeader(Class<?> type, ClassVisitor next) {
        State state = STATES.get(type);
        if (state.headerKinds >= 0) return next;
        Header header = new Header();
        return new ClassVisitor(ASM9, next) {
            @Override
            public FieldVisitor visitField(
                    int access, String name, String desc, String signature, Object value) {
                header.visitField(access, name, desc, signature, value);
                return super.visitField(access, name, desc, signature, value);
            }

            @Override
            public MethodVisitor visitMethod(
                    int access, String name, String desc, String signature, String[] ex) {
                header.visitMethod(access, name, desc, signature, ex);
                return super.visitMethod(access, name, desc, signature, ex);
            }

            @Override
            public void visitEnd() {
                state.headerKinds = header.kinds();
                super.visitEnd();
            }
        };
    }

    private static final ClassValue<Boolean> CANDIDATES =
            new ClassValue<>() {
                @Override
                protected Boolean computeValue(Class<?> type) {
                    if (!FaceSlotHosts.modClass(type) || type.isSynthetic()) return false;
                    // Resource declarations nominate a class. Only JVM input authorizes reads.
                    State state = STATES.get(type);
                    int kinds = state.headerKinds;
                    if (kinds < 0) {
                        // This traversal must supply its own result even when no other matcher
                        // has observed the header, e.g. a class first loaded after preparation.
                        Header header = new Header();
                        if (!FaceSlotHosts.header(type, header)) return false;
                        kinds = header.kinds();
                        state.headerKinds = kinds;
                    }
                    if (kinds <= 0) return false;
                    try (var in =
                            type.getResourceAsStream("/" + Type.getInternalName(type) + ".class")) {
                        if (in == null) return false;
                        var c = new ClassNode();
                        new ClassReader(in)
                                .accept(c, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
                        if ((kinds & Header.SERVICE) != 0 && !SubscriberRules.guards(c).isEmpty())
                            return true;
                        var t = SubscriberRules.tables(c);
                        return (kinds & Header.DIRECTORY) != 0
                                        && !t.guards().isEmpty()
                                        && !t.readers().isEmpty()
                                || (kinds & Header.TICKET) != 0
                                        && t.getters().values().stream()
                                                .anyMatch(
                                                        f -> f.desc().equals("Ljava/lang/Object;"));
                    } catch (IOException | RuntimeException | LinkageError unavailable) {
                        return false;
                    }
                }
            };

    static boolean candidate(Class<?> type) {
        return CANDIDATES.get(type);
    }

    static List<SubscriberRules.Guard> inspect(Class<?> type, ClassNode c, long generation) {
        var guards = SubscriberRules.guards(c);
        var t = SubscriberRules.tables(c);
        var fields = new HashSet<SubscriberRules.Field>();
        guards.forEach(g -> fields.add(g.registry()));
        t.readers().values().forEach(s -> fields.add(s.field()));
        fields.addAll(t.getters().values());
        var slots = new HashMap<SubscriberRules.Field, FaceSlotHosts.Slot>();
        for (var f : fields) slots.put(f, new FaceSlotHosts.Slot(type, f.name(), f.desc()));
        STATES.get(type).schema = new Schema(generation, guards, t, Map.copyOf(slots));
        return guards;
    }

    static boolean instrument(
            MethodNode method, List<SubscriberRules.Guard> guards, long generation, Handle gate) {
        for (var guard : guards)
            if (method.name.equals(guard.method()) && method.desc.equals("()V")) {
                var call = SubscriberRules.guardedWork(method, guard);
                if (call == null) continue;
                var args = new InsnList();
                args.add(new LdcInsnNode(generation));
                args.add(new VarInsnNode(ALOAD, 0));
                args.add(
                        new InvokeDynamicInsnNode(
                                "subscriberSnapshot", "(JLjava/lang/Object;)V", gate));
                method.instructions.insertBefore(call, args);
                return true;
            }
        return false;
    }

    private static Schema schema(Object o, long gen) {
        if (o == null) return null;
        var s = STATES.get(o.getClass()).schema;
        return s != null && s.generation == gen ? s : null;
    }

    static boolean matchesCallback(Object service, long generation, String operation) {
        var s = schema(service, generation);
        if (s == null || s.guards.size() != 1) return false;
        var method = s.guards.get(0).method();
        return method.equals(operation) || (method + "()V").equals(operation);
    }

    static Snapshot snapshot(Object service, long generation, int limit) {
        var s = schema(service, generation);
        if (s == null || s.guards.size() != 1) return null;
        var guard = s.guards.get(0);
        Object registry = s.slots.get(guard.registry()).get(service);
        var r = schema(registry, generation);
        if (r == null || !Type.getDescriptor(registry.getClass()).equals(guard.registry().desc()))
            return new Snapshot(List.of(), false);
        Set<SubscriberRules.Field> guarded = r.tables.guards().get(guard.empty());
        if (guarded == null) return new Snapshot(List.of(), false);
        var result = new Accumulator(limit, generation);
        var visited = new HashSet<SubscriberRules.Field>();
        try {
            for (var reader : guard.readers()) {
                var src = r.tables.readers().get(reader.name() + reader.desc());
                if (src == null || !guarded.contains(src.field())) {
                    result.complete = false;
                    continue;
                }
                if (!visited.add(src.field())) {
                    result.complete = false;
                    continue;
                }
                Object entries = r.slots.get(src.field()).get(registry);
                result.read(entries, src, reader, service.getClass().getClassLoader());
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError inaccessible) {
            result.complete = false;
        }
        return new Snapshot(
                List.copyOf(result.recipients), result.complete && visited.equals(guarded));
    }

    private static final class Accumulator {
        final List<Recipient> recipients = new ArrayList<>();
        final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        final long generation;
        int remaining;
        boolean complete = true;

        Accumulator(int limit, long generation) {
            this.remaining = Math.max(0, Math.min(limit, 256));
            this.generation = generation;
        }

        boolean admit() {
            if (remaining == 0) {
                complete = false;
                return false;
            }
            remaining--;
            return true;
        }

        void read(
                Object entries,
                SubscriberRules.Source src,
                SubscriberRules.Reader reader,
                ClassLoader loader)
                throws ReflectiveOperationException {
            Class<?> iface = Class.forName(reader.contract().replace('/', '.'), false, loader);
            Class<?> ticket = Class.forName(reader.entry().replace('/', '.'), false, loader);
            if (!iface.isInterface() || entries == null) {
                complete = false;
                return;
            }
            if (src.keyed() && entries instanceof Map<?, ?> m && safeMap(m)) {
                if (!fits(m.size())) return;
                for (Object group : m.values()) {
                    if (!admit()) return;
                    if (group instanceof Collection<?> values && safeCollection(values, false))
                        consume(values, reader, iface, ticket);
                    else complete = false;
                }
            } else if (src.keyed()
                    && entries.getClass()
                            .getName()
                            .equals("com.google.common.collect.HashMultimap")) {
                Class<?> multi =
                        Class.forName(SubscriberRules.MULTIMAP.replace('/', '.'), false, loader);
                if (entries.getClass()
                                != Class.forName(
                                        "com.google.common.collect.HashMultimap", false, loader)
                        || !multi.isInstance(entries)) {
                    complete = false;
                    return;
                }
                // HashMultimap's totalSize counts all key/value registrations in O(1).
                // Reject oversize registries before even constructing its values iterator.
                int size = (int) multi.getMethod("size").invoke(entries);
                if (size != 0 && fits(size))
                    consume(
                            (Collection<?>) multi.getMethod("values").invoke(entries),
                            reader,
                            iface,
                            ticket);
            } else if (!src.keyed()
                    && entries instanceof Collection<?> values
                    && safeCollection(values, src.identitySet()))
                consume(values, reader, iface, ticket);
            else complete = false;
        }

        boolean fits(int count) {
            if (count <= remaining) return true;
            complete = false;
            return false;
        }

        void consume(
                Collection<?> values,
                SubscriberRules.Reader reader,
                Class<?> contract,
                Class<?> ticket) {
            if (values.isEmpty() || !fits(values.size())) return;
            for (Object entry : values) {
                if (!admit()) return;
                var e = schema(entry, generation);
                if (e == null || entry.getClass() != ticket) {
                    complete = false;
                    continue;
                }
                var field = e.tables.getters().get(reader.hostGetter() + reader.hostDesc());
                Object callback = field == null ? null : e.slots.get(field).get(entry);
                if (!contract.isInstance(callback)) {
                    complete = false;
                    continue;
                }
                if (seen.add(callback))
                    recipients.add(new Recipient(callback, enclosing(callback, contract)));
            }
        }
    }

    // Only expose the enclosing object when that very object still retains this callback
    // in a final field with the dispatched interface type. No toString or mod accessors.
    private static Object enclosing(Object callback, Class<?> contract) {
        var type = callback.getClass();
        if (!type.isAnonymousClass() && !type.isLocalClass()) return null;
        var owner = type.getEnclosingClass();
        try {
            Object found = null;
            for (var f : type.getDeclaredFields())
                if (f.isSynthetic()
                        && f.getType() == owner
                        && Modifier.isFinal(f.getModifiers())
                        && !Modifier.isStatic(f.getModifiers())
                        && f.trySetAccessible()) {
                    if (found != null) return null;
                    found = f.get(callback);
                }
            if (found == null) return null;
            for (var f : owner.getDeclaredFields())
                if (f.getType() == contract
                        && Modifier.isFinal(f.getModifiers())
                        && !Modifier.isStatic(f.getModifiers())
                        && f.trySetAccessible()
                        && f.get(found) == callback) return found;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError inaccessible) {
            return null;
        }
        return null;
    }

    private static final Class<?> IDENTITY_SET =
            Collections.newSetFromMap(new IdentityHashMap<>()).getClass();

    private static boolean safeMap(Map<?, ?> m) {
        var c = m.getClass();
        return c == IdentityHashMap.class || c == HashMap.class || c == LinkedHashMap.class;
    }

    private static boolean safeCollection(Collection<?> s, boolean identitySet) {
        var c = s.getClass();
        return c == HashSet.class
                || c == LinkedHashSet.class
                || c == ArrayList.class
                || c == LinkedList.class
                || identitySet && c == IDENTITY_SET;
    }

    private SubscriberRegistry() {}
}
