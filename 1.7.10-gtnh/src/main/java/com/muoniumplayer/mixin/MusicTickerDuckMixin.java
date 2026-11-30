package com.muoniumplayer.mixin;

import com.muoniumplayer.core.ncm.music.VanillaMusicDucker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.ISound;
import net.minecraft.client.audio.MusicTicker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 本 mod 播放时短路原版 MusicTicker.update()，并停止当前正在响的原版 BGM。 */
@Mixin(MusicTicker.class)
public abstract class MusicTickerDuckMixin {

    @Unique
    private boolean muonium$stoppedCurrentMusic;

    @Inject(method = "update()V", at = @At("HEAD"), cancellable = true)
    private void muonium$duckVanillaMusic(CallbackInfo ci) {
        if (!VanillaMusicDucker.active()) {
            this.muonium$stoppedCurrentMusic = false;
            return;
        }
        if (!this.muonium$stoppedCurrentMusic) {
            this.muonium$stoppedCurrentMusic = true;
            try {
                MusicTicker self = (MusicTicker) (Object) this;
                ISound current = ((MusicTickerAccessor) self).muonium$getCurrentMusic();
                if (current != null) {
                    Minecraft mc = Minecraft.getMinecraft();
                    if (mc != null && mc.getSoundHandler() != null) {
                        mc.getSoundHandler().stopSound(current);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        ci.cancel();
    }
}
