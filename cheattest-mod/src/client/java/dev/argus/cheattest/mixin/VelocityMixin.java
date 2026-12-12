package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Module antikb : le paquet de vélocité qui concerne le joueur lui-même est ignoré. */
@Mixin(ClientPacketListener.class)
public abstract class VelocityMixin {
    @Inject(method = "handleSetEntityMotion", at = @At("HEAD"), cancellable = true, require = 0)
    private void argustest$noKnockback(ClientboundSetEntityMotionPacket packet, CallbackInfo ci) {
        LocalPlayer p = Minecraft.getInstance().player;
        if (CheatTestClient.ignoreKnockback && p != null && packet.id() == p.getId()) ci.cancel();
    }
}
