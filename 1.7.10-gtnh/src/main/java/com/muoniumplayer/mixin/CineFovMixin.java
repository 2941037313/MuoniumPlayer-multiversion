package com.muoniumplayer.mixin;

import com.muoniumplayer.core.cine.CineDirector;
import net.minecraft.client.renderer.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 卡点运镜的 FOV 节拍脉冲叠加（仅作用于世界投影，不改手部投影）。 */
@Mixin(EntityRenderer.class)
public abstract class CineFovMixin {

    @Inject(method = "getFOVModifier(FZ)F", at = @At("RETURN"), cancellable = true)
    private void muonium$cineFovPunch(float partialTicks, boolean useFovSetting,
                                      CallbackInfoReturnable<Float> cir) {
        if (!useFovSetting || !CineDirector.isActive()) {
            return;
        }
        float offset = CineDirector.fovOffsetDeg(partialTicks);
        if (offset != 0.0F) {
            cir.setReturnValue(cir.getReturnValue() + offset);
        }
    }
}
