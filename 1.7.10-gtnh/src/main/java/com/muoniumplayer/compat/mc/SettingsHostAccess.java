package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.screens.GuiAnnouncements;
import com.muoniumplayer.core.screens.hud.GuiPresetSettings;
import com.muoniumplayer.core.screens.hud.PresetSettingsActions;
import com.muoniumplayer.core.screens.hudstudio.HudStudioScreen;
import net.minecraft.client.Minecraft;

/**
 * 1.7.10 GTNH 宿主触点桥：屏幕切换、窗口高度、主线程判定、玩家名与系统剪贴板。
 */
public final class SettingsHostAccess {

    private SettingsHostAccess() {
    }

    public static int windowPixelHeight() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            return mc == null ? 0 : mc.displayHeight;
        } catch (Throwable unavailable) {
            return 0;
        }
    }

    public static void openPresetSettings(PresetSettingsActions.Mode mode) {
        Minecraft client = Minecraft.getMinecraft();
        net.minecraft.client.gui.GuiScreen parent = client.currentScreen;
        client.displayGuiScreen(new GuiPresetSettings(() -> client.displayGuiScreen(parent), mode));
    }

    public static void openAnnouncements() {
        GuiAnnouncements.open(Minecraft.getMinecraft().currentScreen);
    }

    public static void openHudStudio() {
        Minecraft client = Minecraft.getMinecraft();
        net.minecraft.client.gui.GuiScreen parent = client.currentScreen;
        client.displayGuiScreen(new HudStudioScreen(() -> client.displayGuiScreen(parent)));
    }

    public static boolean isCallingFromMainThread() {
        Minecraft client = Minecraft.getMinecraft();
        return client != null ? client.func_152345_ab() : "Client thread".equals(Thread.currentThread().getName());
    }

    public static void executeOnMainThread(Runnable task) {
        if (task == null) return;
        Minecraft client = Minecraft.getMinecraft();
        if (client == null || client.func_152345_ab()) {
            task.run();
        } else {
            client.func_152344_a(task);
        }
    }

    public static String clientPlayerName() {
        Minecraft client = Minecraft.getMinecraft();
        return client == null || client.getSession() == null ? null : client.getSession().getUsername();
    }

    public static String getClipboardString() {
        try {
            String text = net.minecraft.client.gui.GuiScreen.getClipboardString();
            return text == null ? "" : text;
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void setClipboardString(String copyText) {
        if (copyText == null || copyText.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null) {
            return;
        }
        if (mc.func_152345_ab()) {
            writeClipboard(copyText);
        } else {
            mc.func_152344_a(() -> writeClipboard(copyText));
        }
    }

    private static void writeClipboard(String copyText) {
        try {
            net.minecraft.client.gui.GuiScreen.setClipboardString(copyText);
        } catch (Throwable ignored) {
        }
    }
}
