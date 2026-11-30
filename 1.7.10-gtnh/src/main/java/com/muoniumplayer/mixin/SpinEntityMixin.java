package com.muoniumplayer.mixin;

import com.muoniumplayer.core.ncm.music.MusicSpin;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 陀螺模式的实体旋转（1.7.10）：在 {@code RendererLivingEntity.doRender} 的
 * {@code renderLivingAt} 之后旋转模型（位于原版 push/pop 括号内，名牌/阴影/火焰不受影响）。
 */
@Mixin(RendererLivingEntity.class)
public abstract class SpinEntityMixin {

    @Inject(
            method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/RendererLivingEntity;renderLivingAt(Lnet/minecraft/entity/EntityLivingBase;DDD)V",
                    shift = At.Shift.AFTER
            )
    )
    private void muonium$spinEntity(EntityLivingBase entity, double x, double y, double z,
                                    float entityYaw, float partialTicks, CallbackInfo ci) {
        Minecraft mc = Minecraft.getMinecraft();
        boolean isSelf = mc != null && entity == mc.thePlayer;
        if (!MusicSpin.entitySpins(isSelf, entity instanceof EntityPlayer, true)) {
            return;
        }
        float angle = MusicSpin.entityModelAngle(isSelf, entity.rotationYaw);
        if (angle != 0.0F) {
            GL11.glRotatef(angle, 0.0F, 1.0F, 0.0F);
        }
    }
}
