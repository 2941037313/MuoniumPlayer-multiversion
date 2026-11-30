package com.muoniumplayer.mixin;

import net.minecraft.client.audio.ISound;
import net.minecraft.client.audio.MusicTicker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MusicTicker.class)
public interface MusicTickerAccessor {

    @Accessor("field_147678_c")
    ISound muonium$getCurrentMusic();
}
