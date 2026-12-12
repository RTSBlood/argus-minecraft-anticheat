package dev.argus.cheattest.mixin;

import dev.argus.cheattest.CheatTestClient;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Module xray : toutes les faces d'un minerai sont dessinées, même contre un bloc plein. */
@Mixin(Block.class)
public abstract class XrayFaceMixin {
    @Inject(method = "shouldRenderFace", at = @At("HEAD"), cancellable = true, require = 0)
    private static void argustest$allFaces(BlockState state, BlockState neighborState, Direction face,
                                           CallbackInfoReturnable<Boolean> cir) {
        if (CheatTestClient.xrayBlocks != null) cir.setReturnValue(true);
    }
}
