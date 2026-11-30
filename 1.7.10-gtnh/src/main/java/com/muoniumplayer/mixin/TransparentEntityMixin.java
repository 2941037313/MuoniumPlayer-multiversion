package com.muoniumplayer.mixin;

import com.muoniumplayer.core.ncm.music.TransparentMode;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.EntityLivingBase;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 通透模式的果冻压缩（1.7.10）：在 {@code RendererLivingEntity.doRender} 的
 * {@code renderLivingAt} 之后沿脚底锚点缩放（位于原版 push/pop 括号内，名牌/阴影不受影响）。
 */
@Mixin(RendererLivingEntity.class)
public abstract class TransparentEntityMixin {

    @Inject(
            method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/RendererLivingEntity;renderLivingAt(Lnet/minecraft/entity/EntityLivingBase;DDD)V",
                    shift = At.Shift.AFTER
            )
    )
    private void muonium$transparentSquash(EntityLivingBase entity, double x, double y, double z,
                                           float entityYaw, float partialTicks, CallbackInfo ci) {
        if (!TransparentMode.isEnabled()) {
            return;
        }
        GL11.glScalef(TransparentMode.widthScale(), TransparentMode.heightScale(), 1.0F);
    }
}
