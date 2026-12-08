package net.anixty.ticksight.agent;

import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import static org.objectweb.asm.Opcodes.*;

/** The native block contact callback carries the touched state, level and block position. */
final class BlockContact {
    private static final String PARAMS = "(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/Level;"
            + "Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/Entity;";
    private BlockContact() {}

    static boolean candidate(int access, String name, String desc) {
        if ((access & (ACC_STATIC | ACC_PRIVATE | ACC_ABSTRACT | ACC_NATIVE | ACC_BRIDGE)) != 0
                || !LocationSymbols.method(name).equals("entityInside")) return false;
        String signature = LocationSymbols.descriptor(desc);
        return signature.equals(PARAMS + ")V") || signature.equals(PARAMS + "Lnet/minecraft/world/entity/InsideBlockEffectApplier;Z)V");
    }

    static boolean modBlock(Class<?> type) {
        if (type.getName().startsWith("net.minecraft.")) return false;
        for (Class<?> c = type.getSuperclass(); c != null; c = c.getSuperclass()) {
            if (LocationSymbols.type(c.getName().replace('.', '/')).equals("net/minecraft/world/level/block/Block")) return true;
        }
        return false;
    }

    static boolean handlesContact(MethodNode method) {
        if (!candidate(method.access, method.name, method.desc)) return false;
        // A no-op or a plain forward to the superclass adds no operation at this layer.
        for (var n : method.instructions) {
            int op = n.getOpcode();
            if (op < 0 || op == NOP || op == ALOAD || op == ILOAD || op == RETURN) continue;
            if (op == INVOKESPECIAL && n instanceof MethodInsnNode call
                    && method.name.equals(call.name) && method.desc.equals(call.desc)) continue;
            return true;
        }
        return false;
    }
}
