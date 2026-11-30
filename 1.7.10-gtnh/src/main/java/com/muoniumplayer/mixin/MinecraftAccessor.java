package com.muoniumplayer.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Timer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Minecraft.class)
public interface MinecraftAccessor {

    @Accessor("timer")
    Timer muonium$getTimer();

    @Accessor("debugFPS")
    static int muonium$getDebugFPS() {
        throw new AssertionError();
    }
}
