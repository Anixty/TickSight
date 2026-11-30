package net.anixty.ticksight.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MinecraftServer.class)
public interface MinecraftServerScheduleAccessor {
    //? if <1.21 {
    /*@Accessor("nextTickTime")
    *///?} else {
    @Accessor("nextTickTimeNanos")
    //?}
    void ticksight$setNextTickDeadline(long deadline);
}
