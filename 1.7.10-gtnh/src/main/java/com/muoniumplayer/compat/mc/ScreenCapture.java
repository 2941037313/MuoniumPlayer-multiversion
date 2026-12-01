package com.muoniumplayer.compat.mc;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 抓一帧当前画面存成 PNG，给首启片头当模糊背景（OpenGL Core/Compat 双兼容）。
 */
@Lwjgl3Aware
public final class ScreenCapture {

    private static final String TAG = "[MuoniumPlayer/ScreenCapture] ";
    private static final boolean DEBUG_KEEP = Boolean.getBoolean("muonium.debug.capture");
    private static final AtomicBoolean PENDING = new AtomicBoolean();

    private ScreenCapture() {
    }

    public static final class Frame {
        public final File png;
        public final int width;
        public final int height;

        Frame(File png, int width, int height) {
            this.png = png;
            this.width = width;
            this.height = height;
        }
    }

    public interface Callback {
        void onFrame(Frame frame);
    }

    public static void capture(File pngTarget, Callback callback) {
        if (!PENDING.compareAndSet(false, true)) {
            System.out.println(TAG + "上一次抓帧还没回来，本次忽略");
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.displayWidth <= 0 || mc.displayHeight <= 0) {
            finish(callback, null, "Minecraft 或窗口尺寸不可用");
            return;
        }
        try {
            int width = mc.displayWidth;
            int height = mc.displayHeight;
            ByteBuffer pixels = BufferUtils.createByteBuffer(width * height * 4);
            if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
                if (!com.muoniumplayer.render.skija.AngelicaBackendBridge.readPixelsRgba(0, 0, width, height, pixels)) {
                    finish(callback, null, "SDL_GPU 抓帧暂不可用");
                    return;
                }
            } else {
                int savedPackAlign = GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT);
                int savedPackRow = GL11.glGetInteger(GL11.GL_PACK_ROW_LENGTH);
                int savedPackSkipPx = GL11.glGetInteger(GL11.GL_PACK_SKIP_PIXELS);
                int savedPackSkipRows = GL11.glGetInteger(GL11.GL_PACK_SKIP_ROWS);
                int savedPackBuf = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
                try {
                    if (savedPackBuf != 0) GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                    GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
                    GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
                    GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, 0);
                    GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, 0);
                    GL11.glReadPixels(0, 0, width, height, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
                } finally {
                    GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, savedPackAlign);
                    GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, savedPackRow);
                    GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, savedPackSkipPx);
                    GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, savedPackSkipRows);
                    if (savedPackBuf != 0) GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, savedPackBuf);
                }
            }

            BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            int[] rowBuf = new int[width];
            for (int y = 0; y < height; y++) {
                int srcY = height - 1 - y;
                int base = srcY * width * 4;
                for (int x = 0; x < width; x++) {
                    int idx = base + x * 4;
                    int r = pixels.get(idx) & 0xFF;
                    int g = pixels.get(idx + 1) & 0xFF;
                    int b = pixels.get(idx + 2) & 0xFF;
                    rowBuf[x] = 0xFF000000 | (r << 16) | (g << 8) | b;
                }
                image.setRGB(0, y, width, 1, rowBuf, 0, width);
            }

            File parent = pngTarget.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
                finish(callback, null, "目录建不出来: " + parent);
                return;
            }
            ImageIO.write(image, "png", pngTarget);
            finish(callback, new Frame(pngTarget, width, height), null);
        } catch (Throwable t) {
            finish(callback, null, "抓帧失败: " + t);
        }
    }

    public static boolean keepsDebugCopy() {
        return DEBUG_KEEP;
    }

    public static void release(File png) {
        if (DEBUG_KEEP || png == null) {
            return;
        }
        try {
            Files.deleteIfExists(png.toPath());
        } catch (IOException ignored) {
        }
    }

    private static void finish(Callback callback, Frame frame, String reason) {
        PENDING.set(false);
        if (frame == null) {
            System.out.println(TAG + reason);
        }
        callback.onFrame(frame);
    }
}
