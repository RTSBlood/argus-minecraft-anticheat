package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.client.renderer.block.FluidRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Module xray : l'eau et la lave ne sont plus dessinées (elles restent là pour la physique). */
@Mixin(FluidRenderer.class)
public abstract class XrayFluidMixin {
    @Inject(method = "tesselate", at = @At("HEAD"), cancellable = true, require = 0)
    private void argustest$noFluid(CallbackInfo ci) {
        if (CheatTestClient.xrayBlocks != null) ci.cancel();
    }
}
