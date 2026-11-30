package com.muoniumplayer.mixin;

import com.muoniumplayer.core.ncm.music.MusicSpin;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.model.ModelRenderer;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 陀螺模式·头乱晃（1.7.10）：在 {@code ModelBiped.setRotationAngles} 尾叠加头部偏航/俯仰差值。 */
@Mixin(ModelBiped.class)
public abstract class SpinHeadMixin {

    @Shadow
    public ModelRenderer bipedHead;

    @Shadow
    public ModelRenderer bipedHeadwear;

    @Inject(
            method = "setRotationAngles(FFFFFFLnet/minecraft/entity/Entity;)V",
            at = @At("TAIL")
    )
    private void muonium$spinHead(float limbSwing, float limbSwingAmount, float ageInTicks,
                                  float netHeadYaw, float headPitch, float scaleFactor,
                                  Entity entity, CallbackInfo ci) {
        if (entity == null || bipedHead == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        boolean isSelf = mc != null && entity == mc.thePlayer;
        if (!MusicSpin.headShakeActiveFor(isSelf, entity instanceof EntityPlayer)) {
            return;
        }
        float[] head = MusicSpin.headDeltas();
        if (head[0] == 0.0F && head[1] == 0.0F) {
            return;
        }
        float dy = head[0] * ((float) Math.PI / 180.0F);
        float dx = head[1] * ((float) Math.PI / 180.0F);
        bipedHead.rotateAngleY += dy;
        bipedHead.rotateAngleX += dx;
        if (bipedHeadwear != null) {
            bipedHeadwear.rotateAngleY = bipedHead.rotateAngleY;
            bipedHeadwear.rotateAngleX = bipedHead.rotateAngleX;
        }
    }
}
