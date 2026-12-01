package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.lyrics3d.LyricGlyphAtlas;
import com.muoniumplayer.render.skija.AngelicaBackendBridge;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * {@link LyricGlyphAtlas.Host} 的 GTNH 1.7.10 原生 OpenGL 3.2 Core-Profile 实现。
 *
 * <p>不经 1.7.10 固定管线 {@code DynamicTexture}，直接管理 RGBA8 GL 纹理页 +
 * 完整安全三线性 mip 链（解钳 MAX_LEVEL/MAX_LOD → 生成 → 读回自检，失败永久降级 LINEAR），
 * 并在所有上传窗口内保存/恢复 GL_TEXTURE_BINDING_2D 与 GL_PIXEL_UNPACK_* 状态以兼容 Angelica。
 * 同帧多个新字形上传时将 {@code glGenerateMipmap} 延迟合批到绘制前按页最多执行一次。</p>
 */
@Lwjgl3Aware
final class LyricGlyphAtlasBridge implements LyricGlyphAtlas.Host {

    static final LyricGlyphAtlasBridge INSTANCE = new LyricGlyphAtlasBridge();
    private static final List<PageHandle> DIRTY_MIP_PAGES = new ArrayList<>(4);
    private static ByteBuffer uploadScratch;

    private LyricGlyphAtlasBridge() {
    }

    /** 刷新本帧所有新上传过字形的图集页 mipmap 链（每页每帧最多生成一次）。 */
    static void flushDirtyMipmaps() {
        if (DIRTY_MIP_PAGES.isEmpty()) {
            return;
        }
        if (AngelicaBackendBridge.isSdlGpu()) {
            int prevTex = AngelicaBackendBridge.getBoundTexture2D();
            try {
                for (int i = 0, n = DIRTY_MIP_PAGES.size(); i < n; i++) {
                    PageHandle page = DIRTY_MIP_PAGES.get(i);
                    if (page != null && page.mipDirty && page.texId != 0 && page.mipTop > 0) {
                        AngelicaBackendBridge.bindTexture2D(page.texId);
                        AngelicaBackendBridge.generateMipmap2D();
                        page.mipDirty = false;
                    }
                }
            } finally {
                DIRTY_MIP_PAGES.clear();
                AngelicaBackendBridge.bindTexture2D(prevTex);
            }
            return;
        }
        int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            for (int i = 0, n = DIRTY_MIP_PAGES.size(); i < n; i++) {
                PageHandle page = DIRTY_MIP_PAGES.get(i);
                if (page != null && page.mipDirty && page.texId != 0 && page.mipTop > 0) {
                    GL11.glBindTexture(GL11.GL_TEXTURE_2D, page.texId);
                    GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
                    page.mipDirty = false;
                }
            }
        } finally {
            DIRTY_MIP_PAGES.clear();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
        }
    }

    private static ByteBuffer ensureUploadScratch(int bytes) {
        if (uploadScratch == null || uploadScratch.capacity() < bytes) {
            if (uploadScratch != null) {
                MemoryUtil.memFree(uploadScratch);
            }
            uploadScratch = MemoryUtil.memAlloc(Math.max(bytes, 64 * 1024));
        }
        uploadScratch.clear();
        return uploadScratch;
    }

    @Override
    public Object createPage(int width, int height) {
        return new PageHandle(width, height);
    }

    @Override
    public void uploadCell(Object page, int x, int y, int w, int h, int[] pixelsArgb) {
        if (page instanceof PageHandle handle && pixelsArgb != null && w > 0 && h > 0) {
            handle.uploadSub(x, y, w, h, pixelsArgb);
        }
    }

    @Override
    public void deletePage(Object page) {
        if (!(page instanceof PageHandle handle)) {
            return;
        }
        if (!SettingsHostAccess.isCallingFromMainThread()) {
            SettingsHostAccess.executeOnMainThread(handle::delete);
            return;
        }
        handle.delete();
    }

    static final class PageHandle {
        int texId;
        final int width;
        final int height;
        final int mipTop;
        boolean mipDirty;

        PageHandle(int width, int height) {
            this.width = width;
            this.height = height;

            if (AngelicaBackendBridge.isSdlGpu()) {
                int prevTex = AngelicaBackendBridge.getBoundTexture2D();
                ByteBuffer zeros = MemoryUtil.memCalloc(width * height * 4);
                int id = 0;
                try {
                    id = AngelicaBackendBridge.genTexture();
                    AngelicaBackendBridge.bindTexture2D(id);
                    AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                    AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                    AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                    AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                    AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                    AngelicaBackendBridge.texImage2DRgba(width, height, zeros);
                } finally {
                    MemoryUtil.memFree(zeros);
                    AngelicaBackendBridge.bindTexture2D(prevTex);
                }
                this.texId = id;
                this.mipTop = -1;
                return;
            }

            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);

            ByteBuffer zeros = null;
            int id = 0;
            int top = -1;
            try {
                if (prevPbo != 0) {
                    GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                }
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);

                id = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

                zeros = MemoryUtil.memCalloc(width * height * 4);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, width, height, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, zeros);

                top = setupMipChain(width, height);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
                        top > 0 ? GL11.GL_LINEAR_MIPMAP_LINEAR : GL11.GL_LINEAR);
                if (top <= 0) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                }
            } finally {
                if (zeros != null) {
                    MemoryUtil.memFree(zeros);
                }
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                if (prevPbo != 0) {
                    GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                }
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            }
            this.texId = id;
            this.mipTop = top;
        }

        void uploadSub(int x, int y, int w, int h, int[] pixelsArgb) {
            if (texId == 0 || pixelsArgb.length < w * h) {
                return;
            }
            if (AngelicaBackendBridge.isSdlGpu()) {
                int prevTex = AngelicaBackendBridge.getBoundTexture2D();
                ByteBuffer buf = ensureUploadScratch(w * h * 4);
                try {
                    int count = w * h;
                    for (int i = 0; i < count; i++) {
                        int argb = pixelsArgb[i];
                        buf.put((byte) ((argb >>> 16) & 0xFF));
                        buf.put((byte) ((argb >>> 8) & 0xFF));
                        buf.put((byte) (argb & 0xFF));
                        buf.put((byte) ((argb >>> 24) & 0xFF));
                    }
                    buf.flip();
                    AngelicaBackendBridge.bindTexture2D(texId);
                    AngelicaBackendBridge.texSubImage2DRgba(x, y, w, h, buf);
                } finally {
                    AngelicaBackendBridge.bindTexture2D(prevTex);
                }
                return;
            }
            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);

            ByteBuffer buf = ensureUploadScratch(w * h * 4);
            try {
                int count = w * h;
                for (int i = 0; i < count; i++) {
                    int argb = pixelsArgb[i];
                    buf.put((byte) ((argb >>> 16) & 0xFF));
                    buf.put((byte) ((argb >>> 8) & 0xFF));
                    buf.put((byte) (argb & 0xFF));
                    buf.put((byte) ((argb >>> 24) & 0xFF));
                }
                buf.flip();

                if (prevPbo != 0) {
                    GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                }
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);

                GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, x, y, w, h,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                if (mipTop > 0 && !mipDirty) {
                    mipDirty = true;
                    DIRTY_MIP_PAGES.add(this);
                }
            } finally {
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                if (prevPbo != 0) {
                    GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                }
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            }
        }

        void delete() {
            mipDirty = false;
            if (texId != 0) {
                if (AngelicaBackendBridge.isSdlGpu()) {
                    AngelicaBackendBridge.deleteTexture(texId);
                } else {
                    GL11.glDeleteTextures(texId);
                }
                texId = 0;
            }
        }
    }

    /** 解钳 + 生成完整 mip 链 + 读回自检；失败熔断返回 -1（纯 LINEAR）。 */
    static int setupMipChain(int width, int height) {
        try {
            int top = 31 - Integer.numberOfLeadingZeros(Math.min(width, height));
            if (top < 1) {
                return -1;
            }
            while (GL11.glGetError() != 0) {
                // 清空历史错误位，只检查本次 mip 生成
            }
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL, 0);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, top);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MIN_LOD, 0);
            GL11.glTexParameterf(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LOD, (float) top);
            GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
            int tailW = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, top, GL11.GL_TEXTURE_WIDTH);
            int err = GL11.glGetError();
            if (err != 0 || tailW != Math.max(1, width >> top)) {
                WorldLyricsBridge.traceOnce("mip 链自检失败（err=0x"
                        + Integer.toHexString(err) + " tailW=" + tailW + "），熔断回纯 LINEAR");
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                return -1;
            }
            return top;
        } catch (Throwable t) {
            WorldLyricsBridge.traceOnce("mip 链生成异常，熔断回纯 LINEAR: " + t);
            return -1;
        }
    }
}
