package com.muoniumplayer.compat.lwjgl2;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

import java.util.Locale;

/**
 * LWJGL 2 {@code Sys#openURL} 的 GTNH 兼容桥。
 */
@Lwjgl3Aware
public final class Sys {

    private Sys() {
    }

    public static boolean openURL(String url) {
        if (url == null || url.isBlank()) {
            return false;
        }
        try {
            if (org.lwjglx.Sys.openURL(url)) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
            ProcessBuilder pb;
            if (os.contains("win")) {
                pb = new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url);
            } else if (os.contains("mac")) {
                pb = new ProcessBuilder("open", url);
            } else {
                pb = new ProcessBuilder("xdg-open", url);
            }
            pb.start();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
