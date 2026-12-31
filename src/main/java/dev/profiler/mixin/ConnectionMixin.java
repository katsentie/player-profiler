package dev.profiler.mixin;

import dev.profiler.live.PacketTap;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Every incoming packet passes through Connection.genericsFtw before it's handled. */
@Mixin(Connection.class)
public abstract class ConnectionMixin {
    @Inject(method = "genericsFtw", at = @At("HEAD"))
    private static void playerProfiler$tap(Packet<?> packet, PacketListener listener, CallbackInfo ci) {
        PacketTap.onPacket(packet);
    }
}
