package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Module xray : les blocs hors liste ne sont plus dessinés et ne masquent plus ce qu'il y a derrière. */
@Mixin(BlockBehaviour.BlockStateBase.class)
public abstract class XrayStateMixin {
    @Shadow
    public abstract Block getBlock();

    @Inject(method = "getRenderShape", at = @At("HEAD"), cancellable = true, require = 0)
    private void argustest$hide(CallbackInfoReturnable<RenderShape> cir) {
        if (CheatTestClient.xrayBlocks != null && CheatTestClient.xrayHides(getBlock())) cir.setReturnValue(RenderShape.INVISIBLE);
    }

    /** Sans cela, les sections de chunk cachées derrière de la pierre ne sont même pas construites. */
    @Inject(method = "isSolidRender", at = @At("HEAD"), cancellable = true, require = 0)
    private void argustest$seeThrough(CallbackInfoReturnable<Boolean> cir) {
        if (CheatTestClient.xrayBlocks != null) cir.setReturnValue(false);
    }
}
