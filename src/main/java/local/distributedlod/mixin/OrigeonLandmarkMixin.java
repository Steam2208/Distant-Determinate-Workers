package local.distributedlod.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Skips Origeon landmark placement when running against client-side LocalWorldGenLevel where getLevel() is null. */
@Mixin(targets = "dev.origeon.world.LandmarkFeature", remap = false)
public abstract class OrigeonLandmarkMixin {
    @Inject(method = "placeAt", at = @At("HEAD"), cancellable = true, remap = false)
    private static void dlod$skipWithoutServerLevel(
            WorldGenLevel level, BlockPos pos, RandomSource random, CallbackInfoReturnable<Boolean> cir) {
        if (level.getLevel() == null) {
            cir.setReturnValue(false);
        }
    }
}
