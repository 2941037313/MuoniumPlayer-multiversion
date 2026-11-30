package com.muoniumplayer.mixin;

import com.muoniumplayer.core.cine.CineDirector;
import com.muoniumplayer.core.rendering.rendersystem.RenderSystem;
import com.muoniumplayer.render.skija.SkijaHost;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.EntityRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 卡点运镜转场遮罩与电影黑边渲染入口（1.7.10）：
 * 挂在 {@code EntityRenderer.updateCameraAndRender} 末尾，即使 {@code hideGUI == true} 也能正常绘制。
 */
@Mixin(EntityRenderer.class)
public abstract class CineHudMixin {

    @Shadow
    private Minecraft mc;

    @Inject(method = "updateCameraAndRender(F)V", at = @At("TAIL"))
    private void muonium$cineOverlay(float partialTicks, CallbackInfo ci) {
        if (!CineDirector.isActive() || mc == null || mc.theWorld == null) {
            return;
        }
        Runnable overlay = CineDirector.cineOverlayRunnable();
        if (overlay == null) {
            return;
        }
        if (SkijaHost.beginFrame() == null) {
            return;
        }
        try {
            RenderSystem.refreshResolution();
            overlay.run();
        } catch (Throwable ignored) {
        } finally {
            SkijaHost.endFrame();
        }
    }
}
