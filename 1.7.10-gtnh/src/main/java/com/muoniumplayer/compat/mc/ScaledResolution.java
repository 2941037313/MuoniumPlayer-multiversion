package com.muoniumplayer.compat.mc;

import net.minecraft.client.Minecraft;

/**
 * 1.7.10 {@code net.minecraft.client.gui.ScaledResolution} 的兼容替身。
 */
public final class ScaledResolution {

    private final int scaleFactor;
    private final int scaledWidth;
    private final int scaledHeight;

    public ScaledResolution() {
        this(null);
    }

    public ScaledResolution(Object ignoredMinecraft) {
        Minecraft client = Minecraft.getMinecraft();
        if (client == null || client.displayWidth <= 0 || client.displayHeight <= 0) {
            this.scaleFactor = 1;
            this.scaledWidth = 0;
            this.scaledHeight = 0;
        } else {
            net.minecraft.client.gui.ScaledResolution sr =
                    new net.minecraft.client.gui.ScaledResolution(client, client.displayWidth, client.displayHeight);
            this.scaleFactor = Math.max(1, sr.getScaleFactor());
            this.scaledWidth = sr.getScaledWidth();
            this.scaledHeight = sr.getScaledHeight();
        }
    }

    public int getScaleFactor() {
        return scaleFactor;
    }

    public int getScaledWidth() {
        return scaledWidth;
    }

    public int getScaledHeight() {
        return scaledHeight;
    }
}
