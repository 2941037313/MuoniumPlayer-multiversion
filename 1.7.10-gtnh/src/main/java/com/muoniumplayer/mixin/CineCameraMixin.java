package com.muoniumplayer.mixin;

import com.muoniumplayer.core.cine.CineDirector;
import com.muoniumplayer.core.cine.CinePose;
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
 * 卡点运镜的 1.7.10 相机接管：在 {@code EntityRenderer.orientCamera} 入口以
 * {@link CinePose} 的世界眼位与欧拉角（roll/pitch/yaw）替代原版相机变换。
 */
@Mixin(EntityRenderer.class)
public abstract class CineCameraMixin {

    @Shadow
    private Minecraft mc;

    @Shadow
    private boolean cloudFog;

    @Inject(method = "orientCamera(F)V", at = @At("HEAD"), cancellable = true)
    private void muonium$cineOrientCamera(float partialTicks, CallbackInfo ci) {
        if (!CineDirector.isActive() || mc == null) {
            return;
        }
        EntityLivingBase view = mc.renderViewEntity;
        if (view == null || view != mc.thePlayer || !view.isEntityAlive()) {
            return;
        }
        CinePose pose = CineDirector.currentPose(partialTicks);
        if (pose == null || !pose.isFinite()) {
            return;
        }
        double entX = view.prevPosX + (view.posX - view.prevPosX) * partialTicks;
        double entY = view.prevPosY + (view.posY - view.prevPosY) * partialTicks;
        double entZ = view.prevPosZ + (view.posZ - view.prevPosZ) * partialTicks;

        GL11.glRotatef(pose.rollDeg(), 0.0F, 0.0F, 1.0F);
        GL11.glRotatef(pose.pitchDeg(), 1.0F, 0.0F, 0.0F);
        GL11.glRotatef(pose.yawDeg() + 180.0F, 0.0F, 1.0F, 0.0F);
        GL11.glTranslatef((float) (entX - pose.x()), (float) (entY - pose.y()), (float) (entZ - pose.z()));
        if (mc.renderGlobal != null) {
            this.cloudFog = mc.renderGlobal.hasCloudFog(pose.x(), pose.y(), pose.z(), partialTicks);
        }
        ci.cancel();
    }
}
