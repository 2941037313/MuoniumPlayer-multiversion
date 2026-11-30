package com.muoniumplayer.compat.mc;

import net.minecraft.client.Minecraft;

/**
 * 1.7.10 {@code net.minecraft.client.gui.GuiButton} 的兼容替身。
 */
public class GuiButton extends net.minecraft.client.gui.GuiButton {

    public GuiButton(int id, int x, int y, String displayString) {
        super(id, x, y, displayString);
    }

    public GuiButton(int id, int x, int y, int width, int height, String displayString) {
        super(id, x, y, width, height, displayString);
    }

    public boolean mousePressed(int mouseX, int mouseY) {
        return this.enabled && this.visible
                && mouseX >= this.xPosition && mouseY >= this.yPosition
                && mouseX < this.xPosition + this.width && mouseY < this.yPosition + this.height;
    }

    public void playDownSound() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.getSoundHandler() != null) {
            this.func_146113_a(mc.getSoundHandler());
        }
    }
}
