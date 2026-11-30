package com.muoniumplayer.compat.lwjgl2;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;

import java.lang.reflect.Method;

/**
 * LWJGL 2 {@code Display} 的 GTNH 兼容桥（同时兼容 lwjgl3ify 2.x GLFW 与 lwjgl3ify 3.x SDL3）。
 *
 * <p>通过 {@code org.lwjglx.opengl.Display} 读取窗口句柄、尺寸与可见状态，
 * Win32 HWND 同时探测 GLFW（GTNH 2.8.x）与 SDL3（GTNH 2.9.x）两条后端，
 * 避免对任一窗口后端产生硬编译依赖。</p>
 */
@Lwjgl3Aware
public final class Display {

    private static volatile boolean hwndResolverInitialized;
    private static Method glfwWin32Window;
    private static Method sdlGetWindowProperties;
    private static Method sdlGetPointerProperty;
    private static String sdlWin32HwndProp;

    private Display() {
    }

    /** 返回底层 GLFW 或 SDL 窗口句柄；未创建时返回 0。 */
    public static long getWindowHandle() {
        try {
            if (org.lwjglx.opengl.Display.isCreated()) {
                return org.lwjglx.opengl.Display.getWindow();
            }
        } catch (Throwable ignored) {
        }
        return 0L;
    }

    public static int getWidth() {
        try {
            if (org.lwjglx.opengl.Display.isCreated()) {
                int w = org.lwjglx.opengl.Display.getWidth();
                if (w > 0) return w;
            }
        } catch (Throwable ignored) {
        }
        Minecraft mc = Minecraft.getMinecraft();
        return mc == null ? 0 : mc.displayWidth;
    }

    public static int getHeight() {
        try {
            if (org.lwjglx.opengl.Display.isCreated()) {
                int h = org.lwjglx.opengl.Display.getHeight();
                if (h > 0) return h;
            }
        } catch (Throwable ignored) {
        }
        Minecraft mc = Minecraft.getMinecraft();
        return mc == null ? 0 : mc.displayHeight;
    }

    public static boolean isVisible() {
        try {
            return org.lwjglx.opengl.Display.isCreated() && org.lwjglx.opengl.Display.isVisible();
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isActive() {
        try {
            return org.lwjglx.opengl.Display.isCreated() && org.lwjglx.opengl.Display.isActive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * 获取 Win32 HWND（兼容 GTNH 2.9.x 的 SDL3 与 GTNH 2.8.x 的 GLFW）。
     * 非 Windows 平台或窗口尚未创建时返回 0。
     */
    public static long getHwnd() {
        long handle = getWindowHandle();
        if (handle == 0L) {
            return 0L;
        }
        initHwndResolvers();
        // 优先 SDL3（lwjgl3ify 3.x / GTNH 2.9.0+）
        if (sdlGetWindowProperties != null && sdlGetPointerProperty != null && sdlWin32HwndProp != null) {
            try {
                int props = (Integer) sdlGetWindowProperties.invoke(null, handle);
                if (props != 0) {
                    long hwnd = (Long) sdlGetPointerProperty.invoke(null, props, sdlWin32HwndProp, 0L);
                    if (hwnd != 0L) {
                        return hwnd;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        // 回退 GLFW（lwjgl3ify 2.x / GTNH 2.8.x）
        if (glfwWin32Window != null) {
            try {
                return (Long) glfwWin32Window.invoke(null, handle);
            } catch (Throwable ignored) {
            }
        }
        return 0L;
    }

    private static void initHwndResolvers() {
        if (hwndResolverInitialized) return;
        synchronized (Display.class) {
            if (hwndResolverInitialized) return;
            try {
                Class<?> sdlVideo = Class.forName("org.lwjgl.sdl.SDLVideo");
                Class<?> sdlProps = Class.forName("org.lwjgl.sdl.SDLProperties");
                sdlGetWindowProperties = sdlVideo.getMethod("SDL_GetWindowProperties", long.class);
                sdlGetPointerProperty = sdlProps.getMethod("SDL_GetPointerProperty", int.class, CharSequence.class, long.class);
                sdlWin32HwndProp = (String) sdlVideo.getField("SDL_PROP_WINDOW_WIN32_HWND_POINTER").get(null);
            } catch (Throwable ignored) {
                sdlGetWindowProperties = null;
                sdlGetPointerProperty = null;
                sdlWin32HwndProp = null;
            }
            try {
                Class<?> glfwNative = Class.forName("org.lwjgl.glfw.GLFWNativeWin32");
                glfwWin32Window = glfwNative.getMethod("glfwGetWin32Window", long.class);
            } catch (Throwable ignored) {
                glfwWin32Window = null;
            }
            hwndResolverInitialized = true;
        }
    }
}
