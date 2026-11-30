package com.muoniumplayer.core.screens;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;

/**
 * 原版主菜单底部的「公告」入口按钮（GTNH 1.7.10）。
 */
public final class TitleMenuAnnouncementButton {

    public static final String LABEL = "公告";
    public static final int BUTTON_ID = 0x4D55_0001;

    private static final int WIDTH = 100;
    private static final int HEIGHT = 20;
    private static final int BOTTOM_GAP = 6;

    private TitleMenuAnnouncementButton() {
    }

    public static boolean appliesTo(GuiScreen screen) {
        return screen instanceof GuiMainMenu;
    }

    public static GuiButton create() {
        Minecraft mc = Minecraft.getMinecraft();
        ScaledResolution sr = new ScaledResolution(mc, mc.displayWidth, mc.displayHeight);
        int left = sr.getScaledWidth() / 2 - WIDTH / 2;
        int top = sr.getScaledHeight() - HEIGHT - BOTTOM_GAP;
        return new GuiButton(BUTTON_ID, left, top, WIDTH, HEIGHT, LABEL);
    }

    public static void handleClick(GuiScreen screen, GuiButton button) {
        if (button != null && button.id == BUTTON_ID && appliesTo(screen)) {
            GuiAnnouncements.open(screen);
        }
    }
}
