package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Module nofall : tous les paquets de mouvement annoncent « au sol » (comme un vrai NoFall). */
@Mixin(ServerboundMovePlayerPacket.class)
public abstract class MovePacketMixin {
    @ModifyVariable(method = "<init>", at = @At("HEAD"), argsOnly = true, ordinal = 0)
    private static boolean argustest$spoofOnGround(boolean onGround) {
        return CheatTestClient.spoofGround || onGround;
    }
}
