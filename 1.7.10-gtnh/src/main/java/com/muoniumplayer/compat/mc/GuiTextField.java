package com.muoniumplayer.compat.mc;

import net.minecraft.client.Minecraft;

/**
 * 1.8.9 形态的 {@code GuiTextField} 兼容替身（包装 1.7.10 原版 {@code net.minecraft.client.gui.GuiTextField}）。
 */
public class GuiTextField {

    public final int id;
    public int xPosition;
    public int yPosition;
    public int width;
    public int height;

    private final net.minecraft.client.gui.GuiTextField delegate;

    public GuiTextField(int id, FontRenderer fontRenderer, int x, int y, int width, int height) {
        net.minecraft.client.gui.FontRenderer fr = fontRenderer != null && fontRenderer.delegate() != null
                ? fontRenderer.delegate()
                : Minecraft.getMinecraft().fontRenderer;
        this.id = id;
        this.xPosition = x;
        this.yPosition = y;
        this.width = width;
        this.height = height;
        this.delegate = new net.minecraft.client.gui.GuiTextField(fr, x, y, width, height);
    }

    private void syncGeometry() {
        delegate.xPosition = this.xPosition;
        delegate.yPosition = this.yPosition;
        delegate.width = this.width;
        delegate.height = this.height;
    }

    public void setEnableBackgroundDrawing(boolean enable) {
        delegate.setEnableBackgroundDrawing(enable);
    }

    public void setMaxStringLength(int length) {
        delegate.setMaxStringLength(length);
    }

    public void setTextColor(int color) {
        delegate.setTextColor(color);
    }

    public void setDisabledTextColour(int color) {
        delegate.setDisabledTextColour(color);
    }

    public String getText() {
        return delegate.getText();
    }

    public void setText(String text) {
        delegate.setText(text == null ? "" : text);
    }

    public void setFocused(boolean focused) {
        delegate.setFocused(focused);
    }

    public boolean isFocused() {
        return delegate.isFocused();
    }

    public void setCanLoseFocus(boolean canLoseFocus) {
        delegate.setCanLoseFocus(canLoseFocus);
    }

    public void setCursorPosition(int pos) {
        delegate.setCursorPosition(pos);
    }

    public void setCursorPositionZero() {
        delegate.setCursorPositionZero();
    }

    public void setCursorPositionEnd() {
        delegate.setCursorPositionEnd();
    }

    public void setSelectionPos(int pos) {
        delegate.setSelectionPos(pos);
    }

    public boolean textboxKeyTyped(char typedChar, int keyCode) {
        if (!delegate.isFocused()) {
            return false;
        }
        syncGeometry();
        return delegate.textboxKeyTyped(typedChar, keyCode);
    }

    public boolean mouseClicked(int mouseX, int mouseY, int mouseButton) {
        syncGeometry();
        delegate.mouseClicked(mouseX, mouseY, mouseButton);
        return delegate.isFocused();
    }
}
