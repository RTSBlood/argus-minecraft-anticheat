package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Module blink : les paquets de mouvement sortants sont mis de côté, CheatTestClient les renvoie d'un coup.
 * Les « fins de tick client » sont retenues avec eux, dans l'ordre : un serveur 26.3 expulse (« Invalid move player
 * packet received ») le client qui envoie deux positions sans fin de tick entre les deux.
 */
@Mixin(Connection.class)
public abstract class BlinkMixin {
    @Inject(method = "send(Lnet/minecraft/network/protocol/Packet;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private void argustest$hold(Packet<?> packet, CallbackInfo ci) {
        if (CheatTestClient.holdMoves
                && (packet instanceof ServerboundMovePlayerPacket || packet instanceof ServerboundClientTickEndPacket)) {
            CheatTestClient.held.add(packet);
            ci.cancel();
        }
    }
}
