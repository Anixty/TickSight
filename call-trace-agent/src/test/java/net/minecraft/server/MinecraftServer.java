package net.minecraft.server;

import java.util.function.BooleanSupplier;

/** Minimal server tick ABI in the same test class loader as the publishers. */
public final class MinecraftServer {
    public void tickServer(BooleanSupplier work) { work.getAsBoolean(); }
}
