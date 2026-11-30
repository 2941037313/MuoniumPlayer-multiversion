package com.muoniumplayer.core.screens;

import com.muoniumplayer.render.skija.SkijaHost;
import com.muoniumplayer.render.skija.SkijaNatives;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.ScaledResolution;

import java.util.ArrayList;
import java.util.List;

/**
 * 渲染层停用时的原版 1.7.10 GUI 提示（不依赖 Skia，直接用原版 Gui.drawRect + FontRenderer）。
 */
public final class RenderLayerNotice {

    private static final long DETAILED_WINDOW_NANOS = 60L * 1_000_000_000L;
    private static Long suspendedSince;
    private static boolean detailedShown;

    private static final int MARGIN = 4;
    private static final int LINE_HEIGHT = 10;
    private static final int TEXT_COLOR = 0xFFE6E6E6;
    private static final int BACKDROP = 0xC0101014;
    private static final int BAR_GAP = 4;
    private static final int BAR_HEIGHT = 4;
    private static final int BAR_TRACK = 0xFF2E2E34;
    private static final int BAR_FILL = 0xFF6EDAA0;

    private RenderLayerNotice() {
    }

    public static void draw(boolean onScreen) {
        if (!SkijaHost.isSuspended()) {
            suspendedSince = null;
            detailedShown = false;
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.fontRenderer == null) {
            return;
        }
        long now = System.nanoTime();
        if (suspendedSince == null) {
            suspendedSince = now;
            detailedShown = false;
        }
        boolean downloadVisible = SkijaNatives.nativeDownloadVisible();
        int downloadPercent = SkijaNatives.nativeDownloadPercent();
        boolean detailed = onScreen || !detailedShown || downloadVisible
                || now - suspendedSince < DETAILED_WINDOW_NANOS;
        if (detailed) {
            detailedShown = true;
        }

        SkijaNatives.Status status = SkijaHost.nativeStatus();
        FontRenderer font = mc.fontRenderer;
        ScaledResolution sr = new ScaledResolution(mc, mc.displayWidth, mc.displayHeight);
        int screenWidth = sr.getScaledWidth();
        int screenHeight = sr.getScaledHeight();

        List<String> lines = detailed
                ? detailedLines(status)
                : List.of(headline(status));
        String[] clipped = clipAll(lines, font, screenWidth - MARGIN * 2);

        int widest = 0;
        for (String line : clipped) {
            widest = Math.max(widest, font.getStringWidth(line));
        }
        int height = clipped.length * LINE_HEIGHT + MARGIN * 2
                + (downloadVisible ? BAR_GAP + BAR_HEIGHT : 0);
        int x = MARGIN;
        int y = Math.max(MARGIN, screenHeight - height - MARGIN);

        Gui.drawRect(x, y, x + widest + MARGIN * 2, y + height, BACKDROP);
        for (int index = 0; index < clipped.length; index++) {
            font.drawString(clipped[index], x + MARGIN, y + MARGIN + index * LINE_HEIGHT, TEXT_COLOR);
        }
        if (downloadVisible) {
            drawProgressBar(x + MARGIN, y + MARGIN + clipped.length * LINE_HEIGHT + BAR_GAP, widest, downloadPercent);
        }
    }

    private static void drawProgressBar(int x, int y, int width, int percent) {
        if (width <= 0) return;
        Gui.drawRect(x, y, x + width, y + BAR_HEIGHT, BAR_TRACK);
        if (percent < 0) {
            long sweep = Math.max(8, width / 5);
            long head = (System.currentTimeMillis() / 12L) % (width + sweep) - sweep;
            int from = (int) Math.max(0, head);
            int to = (int) Math.min(width, head + sweep);
            if (to > from) {
                Gui.drawRect(x + from, y, x + to, y + BAR_HEIGHT, BAR_FILL);
            }
            return;
        }
        int fill = (int) Math.min(width, (long) width * Math.max(0, Math.min(100, percent)) / 100L);
        if (fill > 0) {
            Gui.drawRect(x, y, x + fill, y + BAR_HEIGHT, BAR_FILL);
        }
    }

    private static String headline(SkijaNatives.Status status) {
        if (!status.loaded()) {
            if (status.nativeFound()) {
                return "MuoniumPlayer：渲染层原生库加载被系统拒绝";
            }
            if (status.attempted().isEmpty() && SkijaHost.suspendReason() != null) {
                return "MuoniumPlayer：渲染层启动失败（原生库未及尝试）";
            }
            return "MuoniumPlayer：缺 " + status.mappedPlatform() + " 的渲染原生库";
        }
        return "MuoniumPlayer：渲染层启动失败（原生库已加载）";
    }

    private static List<String> detailedLines(SkijaNatives.Status status) {
        List<String> lines = new ArrayList<>();
        lines.add(headline(status));
        if (status.mappedPlatform().startsWith("android")) {
            lines.addAll(com.muoniumplayer.core.rendering.RendererAdviceLines.of(
                    com.muoniumplayer.core.rendering.RendererAdviceLines.GameBranch.LEGACY,
                    com.muoniumplayer.core.rendering.MobileRendererEnv.current().kind().id,
                    true));
        }
        if (!status.loaded()) {
            if (status.attempted().isEmpty() && SkijaHost.suspendReason() != null) {
                lines.add("原因：" + firstSentence(SkijaHost.suspendReason()));
                lines.add("日志里搜 MuoniumPlayer/SkijaHost 看完整记录");
                return lines;
            }
            if (status.nativeFound()) {
                lines.add("原生库已找到（" + status.mappedPlatform() + " " + status.pinnedVersion()
                        + "），但系统加载不了它");
                lines.add("多半是这份库的 ABI 与本机对不上，或文件不完整");
                lines.add("这种情况下再下一遍伴生包没有用——请把 latest.log 发给我们");
                lines.add("日志里搜 MuoniumPlayer/SkijaNatives 与 MuoniumPlayer/runtime");
            } else {
                lines.addAll(SkijaNatives.nativeMissingLines());
            }
        } else {
            lines.add("原因：" + firstSentence(SkijaHost.suspendReason()));
            lines.add("日志里搜 MuoniumPlayer/SkijaHost 看完整记录");
        }
        return lines;
    }

    private static String firstSentence(String raw) {
        if (raw == null || raw.isBlank()) {
            return "未知";
        }
        int cut = raw.indexOf(" | ");
        return cut > 0 ? raw.substring(0, cut) : raw;
    }

    private static String[] clipAll(List<String> lines, FontRenderer font, int maxWidth) {
        List<String> out = new ArrayList<>();
        for (String line : lines) {
            if (font.getStringWidth(line) <= maxWidth || maxWidth <= 0) {
                out.add(line);
                continue;
            }
            String remainder = line;
            while (font.getStringWidth(remainder) > maxWidth && remainder.length() > 1) {
                int cut = breakPoint(remainder, font, maxWidth);
                out.add(remainder.substring(0, cut));
                remainder = remainder.substring(cut);
            }
            out.add(remainder);
        }
        return out.toArray(new String[0]);
    }

    private static int breakPoint(String text, FontRenderer font, int maxWidth) {
        int acc = 0;
        int lastSeparator = -1;
        int lastSpace = -1;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            acc += font.getCharWidth(c);
            if (acc > maxWidth) {
                break;
            }
            if (c == '/' || c == '\\') {
                lastSeparator = i + 1;
            } else if (c == ' ') {
                lastSpace = i + 1;
            }
        }
        if (lastSeparator > 0) return lastSeparator;
        if (lastSpace > 0) return lastSpace;
        return Math.max(1, Math.min(text.length() - 1, maxWidth > 0 ? text.length() - 1 : 1));
    }
}
