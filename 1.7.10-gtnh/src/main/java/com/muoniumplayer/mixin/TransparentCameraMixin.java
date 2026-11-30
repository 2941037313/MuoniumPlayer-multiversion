package com.muoniumplayer.mixin;

import com.muoniumplayer.core.cine.CineDirector;
import com.muoniumplayer.core.ncm.music.TransparentMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.entity.EntityLivingBase;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 通透模式的摄像机眼高跟随（1.7.10）：当玩家被节拍压扁且开启镜头跟随时，
 * 在 {@code orientCamera} 末尾同步降低眼高。
 */
@Mixin(EntityRenderer.class)
public abstract class TransparentCameraMixin {

    @Shadow
    private Minecraft mc;

    @Inject(method = "orientCamera(F)V", at = @At("TAIL"))
    private void muonium$transparentCamera(float partialTicks, CallbackInfo ci) {
        if (CineDirector.isActive() || mc == null || !TransparentMode.cameraFollows()) {
            return;
        }
        EntityLivingBase view = mc.renderViewEntity;
        if (view == null || view != mc.thePlayer || !view.isEntityAlive() || view.isPlayerSleeping()) {
            return;
        }
        float hs = TransparentMode.heightScale();
        if (hs >= 1.0F) {
            return;
        }
        float shiftUp = 1.62F * (1.0F - hs);
        GL11.glTranslatef(0.0F, shiftUp, 0.0F);
    }
}
