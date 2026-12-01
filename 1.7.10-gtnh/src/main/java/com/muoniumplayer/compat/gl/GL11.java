package com.muoniumplayer.compat.gl;

import com.muoniumplayer.render.skija.AngelicaBackendBridge;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * 纹理上传用的 GL 绑定（GTNH 1.7.10 / LWJGL3 + Angelica OpenGL &amp; SDL_GPU/Vulkan 双后端兼容版）。
 *
 * <ul>
 *   <li>OpenGL 后端：直接调用真 LWJGL 3 的 {@code org.lwjgl.opengl.GL11}，并保存/恢复
 *       {@code GL_TEXTURE_BINDING_2D} 与 {@code GL_UNPACK_*} / PBO，避免污染 Angelica 缓存；</li>
 *   <li>SDL_GPU（Vulkan / D3D12 / Metal）后端：自动切到 {@link AngelicaBackendBridge} 的纯 Java
 *       CPU 光栅纹理表，绝不触碰空指针原生 GL 函数，封面/动图/图标由 {@code SkijaImages} 直接采样。</li>
 * </ul>
 */
@Lwjgl3Aware
public class GL11 extends org.lwjgl.opengl.GL11 {

    private static int savedTexture2D = -1;

    protected GL11() {
    }

    public static void glBindTexture(int target, int texture) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.bindRasterTexture(target, texture);
            return;
        }
        if (target == org.lwjgl.opengl.GL11.GL_TEXTURE_2D) {
            if (texture != 0) {
                if (savedTexture2D < 0) {
                    savedTexture2D = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_TEXTURE_BINDING_2D);
                }
                org.lwjgl.opengl.GL11.glBindTexture(target, texture);
            } else {
                int restore = savedTexture2D >= 0 ? savedTexture2D : 0;
                savedTexture2D = -1;
                org.lwjgl.opengl.GL11.glBindTexture(target, restore);
            }
        } else {
            org.lwjgl.opengl.GL11.glBindTexture(target, texture);
        }
    }

    public static void glDeleteTextures(int texture) {
        com.muoniumplayer.render.skija.SkijaImages.invalidate(texture);
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.deleteRasterTexture(texture);
            return;
        }
        if (texture > 0) {
            org.lwjgl.opengl.GL11.glDeleteTextures(texture);
        }
    }

    public static int glGenTextures() {
        if (AngelicaBackendBridge.isSdlGpu()) {
            return AngelicaBackendBridge.genRasterTextureId();
        }
        return org.lwjgl.opengl.GL11.glGenTextures();
    }

    public static void glTexParameteri(int target, int pname, int param) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            return;
        }
        org.lwjgl.opengl.GL11.glTexParameteri(target, pname, param);
    }

    public static void glTexParameterf(int target, int pname, float param) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            return;
        }
        org.lwjgl.opengl.GL11.glTexParameterf(target, pname, param);
    }

    public static void glPixelStorei(int pname, int param) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            return;
        }
        org.lwjgl.opengl.GL11.glPixelStorei(pname, param);
    }

    private static int[] saveAndResetPixelUnpack() {
        int[] saved = new int[5];
        saved[0] = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_UNPACK_ROW_LENGTH);
        saved[1] = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_PIXELS);
        saved[2] = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_ROWS);
        saved[3] = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL11.GL_UNPACK_ALIGNMENT);
        saved[4] = org.lwjgl.opengl.GL11.glGetInteger(org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (saved[4] != 0) {
            org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_ROW_LENGTH, 0);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_PIXELS, 0);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_ROWS, 0);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_ALIGNMENT, 4);
        return saved;
    }

    private static void restorePixelUnpack(int[] saved) {
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_ROW_LENGTH, saved[0]);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_PIXELS, saved[1]);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_SKIP_ROWS, saved[2]);
        org.lwjgl.opengl.GL11.glPixelStorei(org.lwjgl.opengl.GL11.GL_UNPACK_ALIGNMENT, saved[3]);
        if (saved[4] != 0) {
            org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER, saved[4]);
        }
    }

    public static void glTexImage2D(int target, int level, int internalFormat, int width, int height,
                                    int border, int format, int type, ByteBuffer pixels) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.rasterTexImage2D(target, level, width, height, format, pixels);
            return;
        }
        int[] saved = saveAndResetPixelUnpack();
        try {
            org.lwjgl.opengl.GL11.glTexImage2D(target, level, internalFormat, width, height, border,
                    format, type, pixels);
        } finally {
            restorePixelUnpack(saved);
        }
    }

    public static void glTexImage2D(int target, int level, int internalFormat, int width, int height,
                                    int border, int format, int type, IntBuffer pixels) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.rasterTexImage2D(target, level, width, height, format, pixels);
            return;
        }
        int[] saved = saveAndResetPixelUnpack();
        try {
            org.lwjgl.opengl.GL11.glTexImage2D(target, level, internalFormat, width, height, border,
                    format, type, pixels);
        } finally {
            restorePixelUnpack(saved);
        }
    }

    public static void glTexSubImage2D(int target, int level, int xOffset, int yOffset,
                                       int width, int height, int format, int type, ByteBuffer pixels) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.rasterTexSubImage2D(target, level, xOffset, yOffset, width, height, format, pixels);
            return;
        }
        int[] saved = saveAndResetPixelUnpack();
        try {
            org.lwjgl.opengl.GL11.glTexSubImage2D(target, level, xOffset, yOffset, width, height,
                    format, type, pixels);
        } finally {
            restorePixelUnpack(saved);
        }
    }

    public static void glTexSubImage2D(int target, int level, int xOffset, int yOffset,
                                       int width, int height, int format, int type, IntBuffer pixels) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.rasterTexSubImage2D(target, level, xOffset, yOffset, width, height, format, pixels);
            return;
        }
        int[] saved = saveAndResetPixelUnpack();
        try {
            org.lwjgl.opengl.GL11.glTexSubImage2D(target, level, xOffset, yOffset, width, height,
                    format, type, pixels);
        } finally {
            restorePixelUnpack(saved);
        }
    }
}
