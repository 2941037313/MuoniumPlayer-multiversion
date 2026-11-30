package com.muoniumplayer.mixin;

import com.muoniumplayer.core.ncm.music.MusicSpin;
import net.minecraft.client.entity.EntityClientPlayerMP;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * 陀螺模式的包层朝向替换（1.7.10 {@code EntityClientPlayerMP.sendMotionUpdates}）：
 * 替换发包读取点的 {@code rotationYaw} / {@code rotationPitch}，本机视角不受影响。
 */
@Mixin(EntityClientPlayerMP.class)
public abstract class SpinPacketMixin {

    @Redirect(
            method = "sendMotionUpdates()V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/entity/EntityClientPlayerMP;rotationYaw:F",
                    opcode = Opcodes.GETFIELD
            )
    )
    private float muonium$spinPacketYaw(EntityClientPlayerMP player) {
        return MusicSpin.packetYaw(player.rotationYaw);
    }

    @Redirect(
            method = "sendMotionUpdates()V",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/entity/EntityClientPlayerMP;rotationPitch:F",
                    opcode = Opcodes.GETFIELD
            )
    )
    private float muonium$spinPacketPitch(EntityClientPlayerMP player) {
        return MusicSpin.packetPitch(player.rotationPitch);
    }
}
