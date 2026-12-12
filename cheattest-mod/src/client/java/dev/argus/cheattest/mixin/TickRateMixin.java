package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Module timer : le client tourne plus vite que 20 ticks/s (un paquet de mouvement par tick, donc plus de paquets). */
@Mixin(Minecraft.class)
public abstract class TickRateMixin {
    @Inject(method = "getTickTargetMillis", at = @At("RETURN"), cancellable = true)
    private void argustest$faster(float defaultTickTargetMillis, CallbackInfoReturnable<Float> cir) {
        float f = CheatTestClient.timerFactor;
        if (f > 1.0f) cir.setReturnValue(cir.getReturnValue() / f);
    }
}
