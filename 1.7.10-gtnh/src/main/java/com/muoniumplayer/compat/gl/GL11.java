package com.muoniumplayer.compat.gl;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;

/**
 * 纹理上传用的 GL 绑定（GTNH 1.7.10 / LWJGL3 + Angelica 兼容版）。
 *
 * <p>GTNH 中 Angelica（1.x 与 2.x）在内部缓存了 GL 纹理绑定与像素解包状态。
 * 本类位于 {@code Lwjgl3ify-Aware} JAR 内，直接调用真 LWJGL 3 的 {@code org.lwjgl.opengl.GL11}，
 * 为了避免在 Skija 帧外上传纹理（如封面解码回主线程上传）把 Angelica / 原版的
 * {@code GL_TEXTURE_BINDING_2D} 或 {@code GL_UNPACK_*} 冲掉：
 * <ul>
 *   <li>当 {@code glBindTexture(GL_TEXTURE_2D, tex)} 从外部切到非 0 纹理时记住原绑定，
 *       释放（传 0）时还原回原绑定而不是留 0；</li>
 *   <li>每次 {@code glTexImage2D} / {@code glTexSubImage2D} 保存并还原解包参数与 PBO 绑定。</li>
 * </ul>
 */
@Lwjgl3Aware
public class GL11 extends org.lwjgl.opengl.GL11 {

    private static int savedTexture2D = -1;

    protected GL11() {
    }

    public static void glBindTexture(int target, int texture) {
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
        if (texture > 0) {
            org.lwjgl.opengl.GL11.glDeleteTextures(texture);
        }
    }

    public static int glGenTextures() {
        return org.lwjgl.opengl.GL11.glGenTextures();
    }

    public static void glTexParameteri(int target, int pname, int param) {
        org.lwjgl.opengl.GL11.glTexParameteri(target, pname, param);
    }

    public static void glTexParameterf(int target, int pname, float param) {
        org.lwjgl.opengl.GL11.glTexParameterf(target, pname, param);
    }

    public static void glPixelStorei(int pname, int param) {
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
        int[] saved = saveAndResetPixelUnpack();
        try {
            org.lwjgl.opengl.GL11.glTexSubImage2D(target, level, xOffset, yOffset, width, height,
                    format, type, pixels);
        } finally {
            restorePixelUnpack(saved);
        }
    }
}
