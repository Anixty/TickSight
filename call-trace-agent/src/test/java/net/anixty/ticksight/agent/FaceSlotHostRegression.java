package net.anixty.ticksight.agent;

import net.minecraft.core.Direction;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;

final class FaceSlotHostRegression {
    interface Member { void update(int n); }
    interface Factory<P extends Member> extends net.minecraft.world.level.ItemLike {
        Class<P> productType();
        P create();
    }
    static class PartItem<P extends Member> implements Factory<P> {
        final Class<P> token;
        PartItem(Class<P> token) { this.token = token; }
        public Class<P> productType() { throw new AssertionError("item getter invoked"); }
        public P create() { throw new AssertionError("factory invoked"); }
    }
    static class AmbiguousItem extends PartItem<Part> {
        final Class<Part> spare = Part.class;
        AmbiguousItem() { super(Part.class); }
    }
    static class Part implements Member {
        private BlockEntity owner;
        private Direction side;
        public BlockEntity ownerRef() { return owner; }
        Factory<?> installed;
        public Factory<?> componentItem() { return installed; }
        public void update(int n) {}
    }
    static class Ambiguous extends Part { BlockEntity another; }
    static class Host extends BlockEntity {
        Box box = new Box();
        public Member find(Direction face) { return box.fetch(face); }
    }
    static class Box {
        Slots storage = new Slots();
        public Member fetch(Direction face) { return face == null ? null : storage.at(face); }
    }
    static class Slots {
        Member[] slots = new Member[6];
        Member at(Direction face) {
            if (slots == null) return null;
            int index = face.ordinal();
            return slots[index];
        }
    }
    static class ImpureHost extends BlockEntity {
        Member[] slots = new Member[6];
        static int invocations;
        public Member find(Direction face) { invocations++; return slots[face.ordinal()]; }
    }
    static class IndirectHost extends BlockEntity {
        Slots storage = new Slots() { @Override Member at(Direction side) { return slots[0]; } };
        public Member find(Direction face) { return storage.at(face); }
    }
    static void run() throws Exception {
        long generation = 24;
        for (Class<?> type : new Class<?>[]{Host.class, Box.class, Slots.class, Part.class, Ambiguous.class, ImpureHost.class, IndirectHost.class}) {
            FaceSlotHosts.callbacks(type);
            var klass = new ClassNode();
            try (var in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
                new ClassReader(in).accept(klass, 0);
            }
            FaceSlotHosts.inspect(type, klass, generation);
        }
        var host = new Host();
        var part = new Part();
        part.owner = host;
        part.side = Direction.NORTH;
        if (!FaceSlotHosts.callbacks(Part.class).contains("update(I)V"))
            throw new AssertionError("incorrect interface callback set");
        var ambiguous = new Ambiguous();
        ((Part) ambiguous).owner = host;
        ((Part) ambiguous).side = Direction.NORTH;
        host.box.storage.slots[2] = ambiguous;
        if (FaceSlotHosts.match(ambiguous, generation) != null) throw new AssertionError("ambiguous component fields");
        host.box.storage.slots[2] = part;
        var expected = new FaceSlotHosts.Match(host, Direction.NORTH);
        if (!expected.equals(FaceSlotHosts.match(part, generation)) || FaceSlotHosts.match(part, generation + 1) != null)
            throw new AssertionError("current slot not verified");
        part.installed = new PartItem<>(Part.class);
        if (FaceSlotHosts.match(part, generation).associatedItem() != part.installed) throw new AssertionError("part item lost");
        part.installed = new PartItem<>(Ambiguous.class);
        if (!expected.equals(FaceSlotHosts.match(part, generation))) throw new AssertionError("wrong class token");
        part.installed = new AmbiguousItem();
        if (!expected.equals(FaceSlotHosts.match(part, generation))) throw new AssertionError("multiple class tokens");
        host.box.storage.slots[4] = part;
        if (FaceSlotHosts.match(part, generation) != null) throw new AssertionError("shared slots");
        host.box.storage.slots[2] = null;
        if (FaceSlotHosts.match(part, generation) != null) throw new AssertionError("wrong slot");
        host.box = new Box();
        if (FaceSlotHosts.match(part, generation) != null) throw new AssertionError("stale slot");
        var impure = new ImpureHost();
        impure.slots[2] = part;
        part.owner = impure;
        if (FaceSlotHosts.match(part, generation) != null || ImpureHost.invocations != 0) throw new AssertionError("arbitrary accessor");
        var indirect = new IndirectHost();
        indirect.storage.slots[2] = part;
        part.owner = indirect;
        if (FaceSlotHosts.match(part, generation) != null) throw new AssertionError("overridden delegate");
    }
}
