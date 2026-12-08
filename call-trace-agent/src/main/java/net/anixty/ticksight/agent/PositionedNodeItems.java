package net.anixty.ticksight.agent;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Optional item identity for an already verified node. Metadata nominates fields; only current
 * object identity and the game's own item registry can establish the link. No getter is invoked. */
public final class PositionedNodeItems {
    public record Candidate(Object token, Object key) {}
    private record Path(FaceSlotHosts.Slot network, FaceSlotHosts.Slot manager, FaceSlotHosts.Slot token) {}
    private static final ClassValue<List<Path>> PATHS = new ClassValue<>() {
        @Override protected List<Path> computeValue(Class<?> type) {
            var paths = new ArrayList<Path>();
            for (Class<?> c = type; FaceSlotHosts.modClass(c); c = c.getSuperclass()) {
                var bytes = methods(c);
                if (bytes == null) return List.of();
                for (MethodNode m : bytes.methods) {
                    if ((m.access & (ACC_PUBLIC | ACC_FINAL | ACC_STATIC)) != (ACC_PUBLIC | ACC_FINAL)
                            || !m.desc.startsWith("()L")) continue;
                    var code = code(m);
                    if (code.size() != 5 || !self(code.get(0)) || code.get(4).getOpcode() != ARETURN
                            || !(code.get(1) instanceof FieldInsnNode net) || net.getOpcode() != GETFIELD
                            || !net.owner.equals(bytes.name) || !(code.get(2) instanceof FieldInsnNode mgr)
                            || mgr.getOpcode() != GETFIELD || !net.desc.equals("L" + mgr.owner + ";")
                            || !(code.get(3) instanceof MethodInsnNode call) || call.getOpcode() != INVOKEVIRTUAL
                            || !mgr.desc.equals("L" + call.owner + ";") || !m.desc.equals(call.desc)) continue;
                    try {
                        Class<?> network = resolve(c, mgr.owner), manager = resolve(c, call.owner);
                        var token = tokenField(manager, call);
                        if (token != null) paths.add(new Path(new FaceSlotHosts.Slot(c, net.name, net.desc),
                                new FaceSlotHosts.Slot(network, mgr.name, mgr.desc), token));
                    } catch (ClassNotFoundException | RuntimeException | LinkageError unavailable) {
                        // The live node location still stands without an associated item.
                    }
                    if (paths.size() > 1) return List.of();
                }
            }
            return List.copyOf(paths);
        }
    };

    private static ClassNode methods(Class<?> type) {
        String owner = Type.getInternalName(type);
        try (var stream = type.getResourceAsStream("/" + owner + ".class")) {
            if (stream == null) return null;
            var bytes = new ClassNode();
            new ClassReader(stream).accept(bytes, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return owner.equals(bytes.name) ? bytes : null;
        } catch (IOException | RuntimeException | LinkageError unavailable) { return null; }
    }

    private static List<AbstractInsnNode> code(MethodNode m) {
        if (!m.tryCatchBlocks.isEmpty() || m.instructions.size() > 32) return List.of();
        var result = new ArrayList<AbstractInsnNode>();
        for (var n : m.instructions) if (n.getOpcode() >= 0) result.add(n);
        return result;
    }

    private static boolean self(AbstractInsnNode n) {
        return n instanceof VarInsnNode v && v.var == 0 && v.getOpcode() == ALOAD;
    }

    private static Class<?> resolve(Class<?> anchor, String internalName) throws ClassNotFoundException {
        return Class.forName(internalName.replace('/', '.'), false, anchor.getClassLoader());
    }

    private static FaceSlotHosts.Slot tokenField(Class<?> manager, MethodInsnNode call) {
        if (!FaceSlotHosts.modClass(manager)) return null;
        var bytes = methods(manager);
        if (bytes == null) return null;
        for (MethodNode m : bytes.methods) {
            if (!m.name.equals(call.name) || !m.desc.equals(call.desc)) continue;
            var code = code(m);
            if (code.size() != 3 || !self(code.get(0)) || code.get(2).getOpcode() != ARETURN
                    || !(code.get(1) instanceof FieldInsnNode f) || f.getOpcode() != GETFIELD
                    || !call.owner.equals(f.owner) || !call.desc.equals("()" + f.desc)) return null;
            for (FieldNode field : bytes.fields)
                if (field.name.equals(f.name) && field.desc.equals(f.desc)
                        && (field.access & (ACC_FINAL | ACC_STATIC)) == ACC_FINAL)
                    return new FaceSlotHosts.Slot(manager, f.name, f.desc);
        }
        return null;
    }

    private static final ClassValue<List<FaceSlotHosts.Slot>> FINAL_FIELDS = new ClassValue<>() {
        @Override protected List<FaceSlotHosts.Slot> computeValue(Class<?> type) {
            var fields = new ArrayList<FaceSlotHosts.Slot>();
            var visitor = new org.objectweb.asm.ClassVisitor(ASM9) {
                @Override public org.objectweb.asm.FieldVisitor visitField(int access, String name, String desc, String sig, Object val) {
                    if ((access & (ACC_FINAL | ACC_STATIC)) == ACC_FINAL && desc.startsWith("L"))
                        fields.add(new FaceSlotHosts.Slot(type, name, desc));
                    return null;
                }
            };
            return FaceSlotHosts.header(type, visitor) && fields.size() <= 64 ? List.copyOf(fields) : List.of();
        }
    };

    private static Object uniqueField(Object receiver, Class<?> type) {
        FaceSlotHosts.Slot found = null;
        String desc = Type.getDescriptor(type);
        for (var field : FINAL_FIELDS.get(receiver.getClass())) if (field.desc.equals(desc)) {
            if (found != null) return null;
            found = field;
        }
        return found == null ? null : found.get(receiver);
    }

    public static Candidate candidate(Object network, Object node, Class<?> identifierType) {
        if (node == null || network == null) return null;
        for (var path : PATHS.get(node.getClass())) {
            if (path.network.get(node) != network) continue;
            Object manager = path.manager.get(network);
            if (manager == null || manager.getClass() != path.token.owner) continue;
            Object token = path.token.get(manager);
            if (token == null || token.getClass() != path.token.type) continue;
            Object key = uniqueField(token, identifierType);
            if (key != null) return new Candidate(token, key);
        }
        return null;
    }

    public static boolean matchesItem(Object registeredItem, Candidate candidate) {
        return registeredItem != null && candidate != null
                && uniqueField(registeredItem, candidate.token.getClass()) == candidate.token;
    }

    private PositionedNodeItems() {}
}
