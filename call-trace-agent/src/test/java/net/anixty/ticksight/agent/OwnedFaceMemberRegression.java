package net.anixty.ticksight.agent;

import java.lang.reflect.Field;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

/** Grant only a nested helper that the verified parent itself allocated and still holds. */
final class OwnedFaceMemberRegression {
    static class ContractBase { void inheritedWork() {} }
    static class Parent {
        private final Child first;
        private final Child second;
        private static class Child extends ContractBase { Child(Object arg) {} }
        Parent() {
            first = new Child(arg());
            second = new Child(null);
        }
        static Object arg() { return null; }
    }
    static class SubParent extends Parent {}
    static class Mixed {
        private static class Child {}
        private final Child helper;
        Mixed() { helper = new Child(); }
        Mixed(Child other) { helper = other; }
    }
    static class Factory {
        private static class Child {}
        private final Child helper = create();
        static Child create() { return new Child(); }
    }
    static class Branch {
        private static class Child {}
        private final Child helper;
        Branch(boolean useFirst) { helper = useFirst ? new Child() : new Child(); }
    }

    static class Device extends net.minecraft.world.level.block.entity.BlockEntity {
        private final ContractBase helper = new ContractBase();
        public ContractBase getHandler() { return helper; }
    }
    static class SharedDevice extends net.minecraft.world.level.block.entity.BlockEntity {
        private final ContractBase helper;
        SharedDevice(ContractBase supplied) { helper = supplied; }
        public ContractBase getHandler() { return helper; }
    }
    static class OpaqueDevice extends net.minecraft.world.level.block.entity.BlockEntity {
        private final ContractBase helper = new ContractBase();
        public ContractBase getHandler() { return new ContractBase(); }
    }

    static void run() throws Exception {
        long g = 19;
        var device = new Device();
        if (!OwnedFaceMembers.inspect(Device.class, bytes(Device.class), g)
                || !OwnedFaceMembers.members(Device.class, g).get(0).stillReferences(device, device.getHandler())
                || OwnedFaceMembers.inspect(SharedDevice.class, bytes(SharedDevice.class), g)
                || OwnedFaceMembers.inspect(OpaqueDevice.class, bytes(OpaqueDevice.class), g))
            throw new AssertionError("block entity helper needs both fresh construction and a direct accessor");
        var klass = bytes(Parent.class);
        if (!OwnedFaceMembers.inspect(Parent.class, klass, g)) throw new AssertionError("fresh nested members not granted");
        var members = OwnedFaceMembers.members(Parent.class, g);
        if (members.size() != 2 || !OwnedFaceMembers.members(Parent.class, g + 1).isEmpty()) throw new AssertionError("grant count");
        var p = new Parent();
        var other = new Parent();
        var first = members.stream().filter(slot -> slot.read(p) == p.first).findFirst().orElseThrow();
        if (first.type() != Parent.Child.class || !first.stillReferences(p, p.first)
                || first.stillReferences(p, p.second) || first.stillReferences(other, p.first)
                || first.stillReferences(new SubParent(), p.first) || first.stillReferences(p, null)
                || first.read(null) != null) throw new AssertionError("member identity or exact parent");

        Object saved = first.read(p);
        Field field = Parent.class.getDeclaredField("first");
        if (!field.trySetAccessible()) throw new AssertionError("fixture field inaccessible");
        field.set(p, other.first);
        if (first.stillReferences(p, saved)) throw new AssertionError("stale member accepted");
        field.set(p, null);
        if (first.read(p) != null || first.stillReferences(p, null)) throw new AssertionError("null member accepted");

        for (Class<?> invalid : new Class<?>[]{SubParent.class, Mixed.class, Factory.class, Branch.class}) {
            if (OwnedFaceMembers.inspect(invalid, bytes(invalid), g) || !OwnedFaceMembers.members(invalid, g).isEmpty())
                throw new AssertionError("unproven allocation " + invalid);
        }
        if (OwnedFaceMembers.inspect(Parent.class, bytes(Mixed.class), g) || first.read(other) != null
                || !OwnedFaceMembers.members(Parent.class, g).isEmpty()) throw new AssertionError("revoked schema retained");
    }

    private static ClassNode bytes(Class<?> type) throws Exception {
        try (var in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            var node = new ClassNode();
            new ClassReader(in).accept(node, 0);
            return node;
        }
    }
}
