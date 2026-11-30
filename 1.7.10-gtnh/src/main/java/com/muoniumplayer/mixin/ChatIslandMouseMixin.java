package com.muoniumplayer.mixin;

import com.muoniumplayer.core.rendering.DownloadDynamicIsland;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import org.lwjglx.input.Mouse;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 在原版 GuiChat 处理点击前拦截聊天灵动岛音乐卡的按下与抬起事件。 */
@Mixin(GuiScreen.class)
public abstract class ChatIslandMouseMixin {

    @Inject(method = "handleMouseInput()V", at = @At("HEAD"), cancellable = true)
    private void muonium$chatIslandMouseButton(CallbackInfo ci) {
        if (!((Object) this instanceof GuiChat)) {
            return;
        }
        int button = Mouse.getEventButton();
        if (button < 0) {
            return;
        }
        int action = Mouse.getEventButtonState() ? 1 : 0;
        if (DownloadDynamicIsland.handleMusicCardMouseButton(button, action)) {
            ci.cancel();
        }
    }
}
