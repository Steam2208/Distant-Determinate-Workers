package local.distributedlod.mixin;

import com.seibel.distanthorizons.core.render.QuadTree.LodQuadTree;
import com.seibel.distanthorizons.core.render.QuadTree.LodRenderSection;
import com.seibel.distanthorizons.core.util.objects.quadTree.QuadNode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keeps rendered coarse parent LODs visible when finer children under spyglass zoom have not arrived yet. */
@Mixin(value = LodQuadTree.class, remap = false)
public abstract class LodQuadTreeMixin {
    @Inject(method = "isWaitingForTerrain", at = @At("RETURN"), cancellable = true)
    private void dlod$keepParentWhileChildMissing(
            QuadNode<LodRenderSection> parent,
            QuadNode<LodRenderSection> child,
            CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) return;
        if (parent == null || parent.value == null || !parent.value.canRender()) return;
        if (child == null || child.value == null || !child.value.canRender()) return;
        if (!child.value.coversParentTerrain(parent.value)) {
            cir.setReturnValue(true);
        }
    }
}
