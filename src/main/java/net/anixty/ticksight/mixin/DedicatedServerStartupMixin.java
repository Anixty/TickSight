package net.anixty.ticksight.mixin;

import net.anixty.ticksight.TickSight;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(DedicatedServer.class)
public abstract class DedicatedServerStartupMixin {
    @Inject(method = "initServer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerConnectionListener;startTcpServerListener(Ljava/net/InetAddress;I)V"))
    private void ticksight$beforeGamePortOpens(CallbackInfoReturnable<Boolean> callback) {
        TickSight.prepareBeforeListen((DedicatedServer) (Object) this);
    }
}
