package com.muoniumplayer.render.skija;

import io.github.humbleui.skija.ColorAlphaType;
import io.github.humbleui.skija.ColorSpace;
import io.github.humbleui.skija.ColorType;
import io.github.humbleui.skija.Image;
import io.github.humbleui.skija.ImageInfo;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.renderer.Tessellator;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Angelica 2.2+ {@code SDL_GPU}（Vulkan / D3D12 / Metal）后端运行时桥接层。
 *
 * <p>GTNH 2.9.0 正式版在 {@code angelica-modules.cfg} 开启 {@code S:renderBackend=SDL_GPU} 时，
 * Angelica 不创建 OpenGL 上下文，并为 LWJGL 3 注入空指针 GL 函数提供器（任何直接调原生
 * {@code org.lwjgl.opengl.GL*} 的调用都会触发原生空指针崩溃）。本类仅通过反射与
 * {@link MethodHandle} 惰性对接 Angelica 的 {@code BackendManager} 与 {@code GLSM*}，
 * 在 OpenGL 后端（原版 1.7.10 / Angelica 1.x / Angelica 2.x OpenGL）下零开销退回原路径，
 * 在 {@code SDL_GPU} 后端下提供：</p>
 * <ul>
 *   <li>通过 {@code GLSMTextures.beginTextureStaging/commitTextureStaging} 实现 Skia 光栅到
 *       Vulkan 暂存缓冲的零额外拷贝上传与全屏预乘 Alpha 合成；</li>
 *   <li>纯 Java CPU 光栅纹理登记表，承接 {@code DynamicTexture}/{@code TextureUtil} 上传的
 *       封面、动图与图标并直接喂给 {@code SkijaImages.wrap}；</li>
 *   <li>基于 {@code GLSM*} + {@code Tessellator} 的 3D 世界歌词与虚拟音箱线框绘制，
 *       自动经由 Angelica 编译为 SPIR-V / Vulkan 管线。</li>
 * </ul>
 */
@Lwjgl3Aware
public final class AngelicaBackendBridge {

    private static final int GL_ALL_ATTRIB_BITS = 0x000FFFFF;
    private static final int GL_PROJECTION = 0x1701;
    private static final int GL_MODELVIEW = 0x1700;
    private static final int GL_TRIANGLES = 0x0004;
    private static final int GL_LINES = 0x0001;
    private static final int GL_QUADS = 0x0007;
    private static final int GL_TEXTURE_2D = 0x0DE1;
    private static final int GL_TEXTURE0 = 0x84C0;
    private static final int GL_RGBA = 0x1908;
    private static final int GL_RGBA8 = 0x8058;
    private static final int GL_BGRA = 0x80E1;
    private static final int GL_UNSIGNED_BYTE = 0x1401;
    private static final int GL_ONE = 1;
    private static final int GL_SRC_ALPHA = 0x0302;
    private static final int GL_ONE_MINUS_SRC_ALPHA = 0x0303;
    private static final int GL_UNPACK_ROW_LENGTH = 0x0CF2;
    private static final int GL_UNPACK_SKIP_ROWS = 0x0CF3;
    private static final int GL_UNPACK_SKIP_PIXELS = 0x0CF4;
    private static final int GL_UNPACK_ALIGNMENT = 0x0CF5;

    private static volatile boolean backendProbed;
    private static volatile boolean sdlGpuActive;
    private static volatile String cachedBackendName = "OpenGL";

    private static volatile boolean glsmBound;
    private static volatile boolean glsmAvailable;

    // GLSMTextures
    private static MethodHandle mhGenTextures;
    private static MethodHandle mhDeleteTextures;
    private static MethodHandle mhActiveTexture;
    private static MethodHandle mhGetActiveTextureUnit;
    private static MethodHandle mhBindTexture;
    private static MethodHandle mhGetBoundTexture;
    private static MethodHandle mhTexParameteri;
    private static MethodHandle mhTexImage2DByte;
    private static MethodHandle mhTexSubImage2DByte;
    private static MethodHandle mhPixelStorei;
    private static MethodHandle mhGenerateMipmap;
    private static MethodHandle mhEnableTexture;
    private static MethodHandle mhDisableTexture;
    private static MethodHandle mhBeginTextureStaging;
    private static MethodHandle mhCommitTextureStaging;
    private static MethodHandle mhAbandonTextureStaging;

    // TextureStaging interface
    private static MethodHandle mhStagingBuffer;
    private static MethodHandle mhStagingBgra;

    // GLSMAttribStack / GLSMPrograms / GLSMBlend / GLSMDepthStencilAlpha / GLSMRasterizer / GLSMLighting / GLSMFog / GLSMCurrentAttribs / GLSMMatrices / GLSMFramebuffer
    private static MethodHandle mhPushAttrib;
    private static MethodHandle mhPopAttrib;
    private static MethodHandle mhGetActiveProgram;
    private static MethodHandle mhUseProgram;
    private static MethodHandle mhEnableBlend;
    private static MethodHandle mhDisableBlend;
    private static MethodHandle mhBlendFuncSeparate;
    private static MethodHandle mhColorMask;
    private static MethodHandle mhEnableDepthTest;
    private static MethodHandle mhDisableDepthTest;
    private static MethodHandle mhDepthMask;
    private static MethodHandle mhDisableAlphaTest;
    private static MethodHandle mhDisableCull;
    private static MethodHandle mhDisableScissorTest;
    private static MethodHandle mhDisableLighting;
    private static MethodHandle mhDisableFog;
    private static MethodHandle mhColor4f;
    private static MethodHandle mhMatrixMode;
    private static MethodHandle mhPushMatrix;
    private static MethodHandle mhPopMatrix;
    private static MethodHandle mhLoadIdentity;
    private static MethodHandle mhOrtho;
    private static MethodHandle mhLoadMatrixFloat;
    private static MethodHandle mhReadPixelsByte;

    private static final FloatBuffer MATRIX_SCRATCH =
            ByteBuffer.allocateDirect(16 * Float.BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer();

    // ---- SDL_GPU 模式下的 CPU 光栅纹理表（供 SkijaImages 零 GL 采样封面/动图/图标） ----
    private static final AtomicInteger NEXT_RASTER_TEX_ID = new AtomicInteger(100_000);
    private static final Map<Integer, RasterTexture> RASTER_TEXTURES = new HashMap<>();
    private static int boundRasterTexId;

    private static final class RasterTexture {
        int width;
        int height;
        boolean bgra;
        byte[] pixels;
        Image cachedImage;
        boolean dirty = true;

        void closeImage() {
            if (cachedImage != null) {
                cachedImage.close();
                cachedImage = null;
            }
        }
    }

    private AngelicaBackendBridge() {
    }

    /** 当前是否运行在 Angelica 2.2+ 的 {@code SDL_GPU}（Vulkan / D3D12 / Metal）后端。 */
    public static boolean isSdlGpu() {
        if (backendProbed) {
            return sdlGpuActive;
        }
        synchronized (AngelicaBackendBridge.class) {
            if (backendProbed) {
                return sdlGpuActive;
            }
            boolean detected = false;
            String name = "OpenGL";
            try {
                Class<?> bm = Class.forName("com.gtnewhorizons.angelica.glsm.backend.BackendManager");
                Field f = bm.getField("RENDER_BACKEND");
                Object rb = f.get(null);
                if (rb == null) {
                    // BackendManager 尚未初始化完毕：暂不固化，待首次渲染再探测
                    return false;
                }
                try {
                    Object res = rb.getClass().getMethod("isSDLGPU").invoke(rb);
                    detected = Boolean.TRUE.equals(res);
                } catch (NoSuchMethodException ignored) {
                    detected = rb.getClass().getName().contains("SDLGPU");
                }
                try {
                    Object n = rb.getClass().getMethod("getName").invoke(rb);
                    if (n != null) {
                        name = n.toString();
                    }
                } catch (Throwable ignored) {
                }
            } catch (ClassNotFoundException ignored) {
                // 非 Angelica 2.2+（原版 1.7.10 或 Angelica 1.x）
                detected = false;
            } catch (Throwable t) {
                detected = false;
            }
            sdlGpuActive = detected;
            cachedBackendName = name;
            backendProbed = true;
            return sdlGpuActive;
        }
    }

    public static String backendName() {
        isSdlGpu();
        return cachedBackendName;
    }

    /** 确认已绑定 Angelica GLSM 静态方法句柄。 */
    public static boolean ensureGlsm() {
        if (glsmBound) {
            return glsmAvailable;
        }
        synchronized (AngelicaBackendBridge.class) {
            if (glsmBound) {
                return glsmAvailable;
            }
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                Class<?> tex = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMTextures");
                Class<?> blend = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMBlend");
                Class<?> dsa = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMDepthStencilAlpha");
                Class<?> rast = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMRasterizer");
                Class<?> light = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMLighting");
                Class<?> fog = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMFog");
                Class<?> prog = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMPrograms");
                Class<?> attr = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMCurrentAttribs");
                Class<?> mat = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMMatrices");
                Class<?> stack = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMAttribStack");
                Class<?> fbo = Class.forName("com.gtnewhorizons.angelica.glsm.GLSMFramebuffer");

                mhGenTextures = lookup.findStatic(tex, "glGenTextures", MethodType.methodType(int.class));
                mhDeleteTextures = lookup.findStatic(tex, "glDeleteTextures", MethodType.methodType(void.class, int.class));
                mhActiveTexture = lookup.findStatic(tex, "glActiveTexture", MethodType.methodType(void.class, int.class));
                mhGetActiveTextureUnit = findOptional(lookup, tex, "getActiveTextureUnit", MethodType.methodType(int.class));
                mhBindTexture = lookup.findStatic(tex, "glBindTexture", MethodType.methodType(void.class, int.class, int.class));
                mhGetBoundTexture = findOptional(lookup, tex, "getBoundTextureForServerState", MethodType.methodType(int.class, int.class));
                mhTexParameteri = lookup.findStatic(tex, "glTexParameteri", MethodType.methodType(void.class, int.class, int.class, int.class));
                mhTexImage2DByte = lookup.findStatic(tex, "glTexImage2D",
                        MethodType.methodType(void.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, ByteBuffer.class));
                mhTexSubImage2DByte = lookup.findStatic(tex, "glTexSubImage2D",
                        MethodType.methodType(void.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, ByteBuffer.class));
                mhPixelStorei = lookup.findStatic(tex, "glPixelStorei", MethodType.methodType(void.class, int.class, int.class));
                mhGenerateMipmap = findOptional(lookup, tex, "glGenerateMipmap", MethodType.methodType(void.class, int.class));
                mhEnableTexture = lookup.findStatic(tex, "enableTexture", MethodType.methodType(void.class));
                mhDisableTexture = lookup.findStatic(tex, "disableTexture", MethodType.methodType(void.class));

                try {
                    Class<?> stagingIface = Class.forName("com.gtnewhorizons.angelica.glsm.texture.TextureStaging");
                    mhBeginTextureStaging = lookup.findStatic(tex, "beginTextureStaging",
                            MethodType.methodType(stagingIface, int.class, int.class, int.class, int.class, int.class));
                    mhCommitTextureStaging = lookup.findStatic(tex, "commitTextureStaging",
                            MethodType.methodType(boolean.class, stagingIface));
                    mhAbandonTextureStaging = lookup.findStatic(tex, "abandonTextureStaging",
                            MethodType.methodType(void.class, stagingIface));
                    mhStagingBuffer = lookup.findVirtual(stagingIface, "buffer", MethodType.methodType(ByteBuffer.class));
                    mhStagingBgra = lookup.findVirtual(stagingIface, "bgra", MethodType.methodType(boolean.class));
                } catch (Throwable ignored) {
                    mhBeginTextureStaging = null;
                    mhCommitTextureStaging = null;
                    mhAbandonTextureStaging = null;
                    mhStagingBuffer = null;
                    mhStagingBgra = null;
                }

                mhPushAttrib = lookup.findStatic(stack, "glPushAttrib", MethodType.methodType(void.class, int.class));
                mhPopAttrib = lookup.findStatic(stack, "glPopAttrib", MethodType.methodType(void.class));
                mhGetActiveProgram = findOptional(lookup, prog, "getActiveProgram", MethodType.methodType(int.class));
                mhUseProgram = lookup.findStatic(prog, "glUseProgram", MethodType.methodType(void.class, int.class));
                mhEnableBlend = lookup.findStatic(blend, "enableBlend", MethodType.methodType(void.class));
                mhDisableBlend = lookup.findStatic(blend, "disableBlend", MethodType.methodType(void.class));
                mhBlendFuncSeparate = lookup.findStatic(blend, "glBlendFuncSeparate",
                        MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
                mhColorMask = lookup.findStatic(blend, "glColorMask",
                        MethodType.methodType(void.class, boolean.class, boolean.class, boolean.class, boolean.class));
                mhEnableDepthTest = lookup.findStatic(dsa, "enableDepthTest", MethodType.methodType(void.class));
                mhDisableDepthTest = lookup.findStatic(dsa, "disableDepthTest", MethodType.methodType(void.class));
                mhDepthMask = lookup.findStatic(dsa, "glDepthMask", MethodType.methodType(void.class, boolean.class));
                mhDisableAlphaTest = lookup.findStatic(dsa, "disableAlphaTest", MethodType.methodType(void.class));
                mhDisableCull = lookup.findStatic(rast, "disableCull", MethodType.methodType(void.class));
                mhDisableScissorTest = lookup.findStatic(rast, "disableScissorTest", MethodType.methodType(void.class));
                mhDisableLighting = lookup.findStatic(light, "disableLighting", MethodType.methodType(void.class));
                mhDisableFog = lookup.findStatic(fog, "disableFog", MethodType.methodType(void.class));
                mhColor4f = lookup.findStatic(attr, "glColor4f",
                        MethodType.methodType(void.class, float.class, float.class, float.class, float.class));
                mhMatrixMode = lookup.findStatic(mat, "glMatrixMode", MethodType.methodType(void.class, int.class));
                mhPushMatrix = lookup.findStatic(mat, "glPushMatrix", MethodType.methodType(void.class));
                mhPopMatrix = lookup.findStatic(mat, "glPopMatrix", MethodType.methodType(void.class));
                mhLoadIdentity = lookup.findStatic(mat, "glLoadIdentity", MethodType.methodType(void.class));
                mhOrtho = lookup.findStatic(mat, "glOrtho",
                        MethodType.methodType(void.class, double.class, double.class, double.class, double.class, double.class, double.class));
                mhLoadMatrixFloat = lookup.findStatic(mat, "glLoadMatrix", MethodType.methodType(void.class, FloatBuffer.class));
                mhReadPixelsByte = findOptional(lookup, fbo, "glReadPixels",
                        MethodType.methodType(void.class, int.class, int.class, int.class, int.class, int.class, int.class, ByteBuffer.class));

                glsmAvailable = true;
            } catch (Throwable t) {
                System.err.println("[MuoniumPlayer/SDLGPU] 绑定 Angelica GLSM 失败: " + t);
                glsmAvailable = false;
            }
            glsmBound = true;
            return glsmAvailable;
        }
    }

    private static MethodHandle findOptional(MethodHandles.Lookup lookup, Class<?> cls, String name, MethodType type) {
        try {
            return lookup.findStatic(cls, name, type);
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ==================== Angelica GLSM 纹理与暂存操作 ====================

    public static int genTexture() {
        if (!ensureGlsm()) return 0;
        try {
            return (int) mhGenTextures.invokeExact();
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    public static void deleteTexture(int texId) {
        if (texId <= 0 || !ensureGlsm()) return;
        try {
            mhDeleteTextures.invokeExact(texId);
        } catch (Throwable ignored) {
        }
    }

    public static void bindTexture2D(int texId) {
        if (!ensureGlsm()) return;
        try {
            mhBindTexture.invokeExact(GL_TEXTURE_2D, texId);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    public static int getBoundTexture2D() {
        if (!ensureGlsm() || mhGetBoundTexture == null) return 0;
        try {
            return (int) mhGetBoundTexture.invokeExact(0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int getActiveTextureUnit() {
        if (!ensureGlsm() || mhGetActiveTextureUnit == null) return 0;
        try {
            return (int) mhGetActiveTextureUnit.invokeExact();
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static void activeTexture(int unit) {
        if (!ensureGlsm()) return;
        try {
            mhActiveTexture.invokeExact(unit);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    public static void texParameteri(int target, int pname, int param) {
        if (!ensureGlsm()) return;
        try {
            mhTexParameteri.invokeExact(target, pname, param);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    public static void resetUnpackState() {
        if (!ensureGlsm()) return;
        try {
            mhPixelStorei.invokeExact(GL_UNPACK_ROW_LENGTH, 0);
            mhPixelStorei.invokeExact(GL_UNPACK_SKIP_ROWS, 0);
            mhPixelStorei.invokeExact(GL_UNPACK_SKIP_PIXELS, 0);
            mhPixelStorei.invokeExact(GL_UNPACK_ALIGNMENT, 4);
        } catch (Throwable ignored) {
        }
    }

    public static void texImage2DRgba(int width, int height, ByteBuffer pixels) {
        if (!ensureGlsm()) return;
        try {
            resetUnpackState();
            mhTexImage2DByte.invokeExact(GL_TEXTURE_2D, 0, GL_RGBA8, width, height, 0,
                    GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    public static void texSubImage2DRgba(int x, int y, int width, int height, ByteBuffer pixels) {
        texSubImage2DPixels(x, y, width, height, false, pixels);
    }

    public static void texSubImage2DPixels(int x, int y, int width, int height, boolean bgra, ByteBuffer pixels) {
        if (!ensureGlsm()) return;
        try {
            resetUnpackState();
            mhTexSubImage2DByte.invokeExact(GL_TEXTURE_2D, 0, x, y, width, height,
                    bgra ? GL_BGRA : GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    public static void generateMipmap2D() {
        if (!ensureGlsm() || mhGenerateMipmap == null) return;
        try {
            mhGenerateMipmap.invokeExact(GL_TEXTURE_2D);
        } catch (Throwable ignored) {
        }
    }

    public static void blendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        if (!ensureGlsm()) return;
        try {
            mhBlendFuncSeparate.invokeExact(srcRgb, dstRgb, srcAlpha, dstAlpha);
        } catch (Throwable ignored) {
        }
    }

    public static boolean readPixelsRgba(int x, int y, int width, int height, ByteBuffer out) {
        if (!ensureGlsm() || mhReadPixelsByte == null) return false;
        try {
            mhReadPixelsByte.invokeExact(x, y, width, height, GL_RGBA, GL_UNSIGNED_BYTE, out);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean supportsTextureStaging() {
        return ensureGlsm() && mhBeginTextureStaging != null && mhCommitTextureStaging != null
                && mhStagingBuffer != null && mhStagingBgra != null;
    }

    /** 申请当前绑定 2D 纹理的零拷贝 Vulkan 暂存缓冲；不支持或状态异常返回 null。 */
    public static Object beginTextureStaging(int level, int x, int y, int width, int height) {
        if (!supportsTextureStaging()) return null;
        try {
            resetUnpackState();
            return mhBeginTextureStaging.invoke(level, x, y, width, height);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static ByteBuffer stagingBuffer(Object staging) {
        if (staging == null || mhStagingBuffer == null) return null;
        try {
            return (ByteBuffer) mhStagingBuffer.invoke(staging);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean stagingIsBgra(Object staging) {
        if (staging == null || mhStagingBgra == null) return false;
        try {
            return (boolean) mhStagingBgra.invoke(staging);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean commitTextureStaging(Object staging) {
        if (staging == null || mhCommitTextureStaging == null) return false;
        try {
            return (boolean) mhCommitTextureStaging.invoke(staging);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void abandonTextureStaging(Object staging) {
        if (staging == null || mhAbandonTextureStaging == null) return;
        try {
            mhAbandonTextureStaging.invoke(staging);
        } catch (Throwable ignored) {
        }
    }

    // ==================== 全屏 HUD 合成与 3D 世界绘制（走 Angelica Vulkan FFP） ====================

    /**
     * 将 Skia 渲染好的预乘 Alpha 纹理作为单张全屏四边形合成到当前帧缓冲。
     * 全程仅通过 Angelica {@code GLSM*} + {@link Tessellator}，零原生 OpenGL 调用。
     */
    public static void compositeHudTexture(int texId, int guiWidth, int guiHeight) {
        if (texId <= 0 || guiWidth <= 0 || guiHeight <= 0 || !ensureGlsm()) {
            return;
        }
        int prevProg = 0;
        int prevUnit = 0;
        int prevTex0 = 0;
        try {
            if (mhGetActiveProgram != null) {
                prevProg = (int) mhGetActiveProgram.invokeExact();
            }
            if (mhGetActiveTextureUnit != null) {
                prevUnit = (int) mhGetActiveTextureUnit.invokeExact();
            }
            if (mhGetBoundTexture != null) {
                prevTex0 = (int) mhGetBoundTexture.invokeExact(0);
            }
            mhPushAttrib.invokeExact(GL_ALL_ATTRIB_BITS);
            mhMatrixMode.invokeExact(GL_PROJECTION);
            mhPushMatrix.invokeExact();
            mhLoadIdentity.invokeExact();
            mhOrtho.invokeExact(0.0, (double) guiWidth, (double) guiHeight, 0.0, -1000.0, 1000.0);
            mhMatrixMode.invokeExact(GL_MODELVIEW);
            mhPushMatrix.invokeExact();
            mhLoadIdentity.invokeExact();

            try {
                if (prevProg != 0) {
                    mhUseProgram.invokeExact(0);
                }
                mhDisableScissorTest.invokeExact();
                mhDisableDepthTest.invokeExact();
                mhDepthMask.invokeExact(false);
                mhDisableLighting.invokeExact();
                mhDisableFog.invokeExact();
                mhDisableAlphaTest.invokeExact();
                mhDisableCull.invokeExact();
                mhColorMask.invokeExact(true, true, true, true);
                mhEnableBlend.invokeExact();
                // Skia 输出预乘 Alpha：GL_ONE + GL_ONE_MINUS_SRC_ALPHA
                mhBlendFuncSeparate.invokeExact(GL_ONE, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                mhActiveTexture.invokeExact(GL_TEXTURE0);
                mhEnableTexture.invokeExact();
                mhBindTexture.invokeExact(GL_TEXTURE_2D, texId);
                mhColor4f.invokeExact(1f, 1f, 1f, 1f);

                Tessellator t = Tessellator.instance;
                t.startDrawingQuads();
                t.setColorRGBA_F(1f, 1f, 1f, 1f);
                // Skia 光栅行 0 为屏幕顶部 → v=0 对应 y=0，v=1 对应 y=guiHeight
                t.addVertexWithUV(0.0, (double) guiHeight, 0.0, 0.0, 1.0);
                t.addVertexWithUV((double) guiWidth, (double) guiHeight, 0.0, 1.0, 1.0);
                t.addVertexWithUV((double) guiWidth, 0.0, 0.0, 1.0, 0.0);
                t.addVertexWithUV(0.0, 0.0, 0.0, 0.0, 0.0);
                t.draw();
            } finally {
                mhMatrixMode.invokeExact(GL_PROJECTION);
                mhPopMatrix.invokeExact();
                mhMatrixMode.invokeExact(GL_MODELVIEW);
                mhPopMatrix.invokeExact();
                mhPopAttrib.invokeExact();
                mhActiveTexture.invokeExact(GL_TEXTURE0);
                mhBindTexture.invokeExact(GL_TEXTURE_2D, prevTex0);
                if (prevUnit != 0) {
                    mhActiveTexture.invokeExact(GL_TEXTURE0 + prevUnit);
                }
                if (prevProg != 0) {
                    mhUseProgram.invokeExact(prevProg);
                }
            }
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    // ---- 3D 歌词单帧合批通道状态（整帧仅 pushAttrib/popAttrib 一次，避免逐桶反复切换状态） ----
    private static boolean worldPassPending;
    private static boolean worldPassActive;
    private static float[] worldPassProjMat;
    private static int worldPassPrevProg;
    private static int worldPassPrevUnit;
    private static int worldPassPrevTex0;
    private static boolean worldPassAdditiveSet;
    private static boolean worldPassLastAdditive;

    /** 标记 3D 歌词绘制帧开始（延迟到首个顶点桶真正提交时才进入 GLSM 状态通道）。 */
    public static void beginWorldLyricsPass(float[] projMat) {
        worldPassPending = true;
        worldPassActive = false;
        worldPassProjMat = projMat;
        worldPassAdditiveSet = false;
    }

    /** 结束 3D 歌词绘制帧，整帧统一还原一次 GLSM 状态。 */
    public static void endWorldLyricsPass() {
        worldPassPending = false;
        worldPassProjMat = null;
        if (!worldPassActive) {
            return;
        }
        worldPassActive = false;
        worldPassAdditiveSet = false;
        try {
            mhMatrixMode.invokeExact(GL_PROJECTION);
            mhPopMatrix.invokeExact();
            mhMatrixMode.invokeExact(GL_MODELVIEW);
            mhPopMatrix.invokeExact();
            mhPopAttrib.invokeExact();
            mhActiveTexture.invokeExact(GL_TEXTURE0);
            mhBindTexture.invokeExact(GL_TEXTURE_2D, worldPassPrevTex0);
            if (worldPassPrevUnit != 0) {
                mhActiveTexture.invokeExact(GL_TEXTURE0 + worldPassPrevUnit);
            }
            if (worldPassPrevProg != 0) {
                mhUseProgram.invokeExact(worldPassPrevProg);
            }
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    private static void enterWorldLyricsPass(float[] projMat) throws Throwable {
        worldPassPrevProg = mhGetActiveProgram != null ? (int) mhGetActiveProgram.invokeExact() : 0;
        worldPassPrevUnit = mhGetActiveTextureUnit != null ? (int) mhGetActiveTextureUnit.invokeExact() : 0;
        worldPassPrevTex0 = mhGetBoundTexture != null ? (int) mhGetBoundTexture.invokeExact(0) : 0;

        mhPushAttrib.invokeExact(GL_ALL_ATTRIB_BITS);
        mhMatrixMode.invokeExact(GL_PROJECTION);
        mhPushMatrix.invokeExact();
        MATRIX_SCRATCH.clear();
        MATRIX_SCRATCH.put(projMat, 0, 16).flip();
        mhLoadMatrixFloat.invokeExact(MATRIX_SCRATCH);
        mhMatrixMode.invokeExact(GL_MODELVIEW);
        mhPushMatrix.invokeExact();

        if (worldPassPrevProg != 0) {
            mhUseProgram.invokeExact(0);
        }
        mhDisableScissorTest.invokeExact();
        mhDisableDepthTest.invokeExact();
        mhDepthMask.invokeExact(false);
        mhDisableLighting.invokeExact();
        mhDisableFog.invokeExact();
        mhDisableAlphaTest.invokeExact();
        mhDisableCull.invokeExact();
        mhColorMask.invokeExact(true, true, true, true);
        mhEnableBlend.invokeExact();
        mhActiveTexture.invokeExact(GL_TEXTURE0);
        mhEnableTexture.invokeExact();

        worldPassActive = true;
        worldPassAdditiveSet = false;
    }

    /**
     * 在 {@code SDL_GPU} 模式下经由 Angelica FFP + {@link Tessellator} 绘制 3D 歌词顶点桶
     * （每顶点 9 float：{@code x, y, z, u, v, r, g, b, a}，三角形列表）。
     */
    public static void drawWorldQuadBucket(float[] projMat, float[] mvMat,
                                           int texId, boolean additive,
                                           float[] verts, int floatCount) {
        if (texId <= 0 || verts == null || floatCount < 27 || !ensureGlsm()) {
            return;
        }
        try {
            if (worldPassPending) {
                if (!worldPassActive) {
                    enterWorldLyricsPass(worldPassProjMat != null ? worldPassProjMat : projMat);
                }
                MATRIX_SCRATCH.clear();
                MATRIX_SCRATCH.put(mvMat, 0, 16).flip();
                mhLoadMatrixFloat.invokeExact(MATRIX_SCRATCH);
                if (!worldPassAdditiveSet || worldPassLastAdditive != additive) {
                    if (additive) {
                        mhBlendFuncSeparate.invokeExact(GL_SRC_ALPHA, GL_ONE, GL_ONE, GL_ONE);
                    } else {
                        mhBlendFuncSeparate.invokeExact(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                                GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                    }
                    worldPassLastAdditive = additive;
                    worldPassAdditiveSet = true;
                }
                mhBindTexture.invokeExact(GL_TEXTURE_2D, texId);
                Tessellator t = Tessellator.instance;
                t.startDrawing(GL_TRIANGLES);
                for (int i = 0; i + 8 < floatCount; i += 9) {
                    t.setColorRGBA_F(verts[i + 5], verts[i + 6], verts[i + 7], verts[i + 8]);
                    t.addVertexWithUV(verts[i], verts[i + 1], verts[i + 2], verts[i + 3], verts[i + 4]);
                }
                t.draw();
                return;
            }
            // 独立调用回退（未包裹在 beginWorldLyricsPass/endWorldLyricsPass 中时）
            beginWorldLyricsPass(projMat);
            try {
                drawWorldQuadBucket(projMat, mvMat, texId, additive, verts, floatCount);
            } finally {
                endWorldLyricsPass();
            }
        } catch (Throwable t) {
            throw propagate(t);
        }
    }

    /** 在 {@code SDL_GPU} 模式下绘制 3D 虚拟音箱线框（每顶点 7 float：{@code x, y, z, r, g, b, a}）。 */
    public static void drawWorldLines(float[] projMat, float[] mvMat, FloatBuffer verts, int vertCount) {
        if (verts == null || vertCount < 2 || !ensureGlsm()) {
            return;
        }
        int prevProg = 0;
        try {
            if (mhGetActiveProgram != null) {
                prevProg = (int) mhGetActiveProgram.invokeExact();
            }
            mhPushAttrib.invokeExact(GL_ALL_ATTRIB_BITS);
            mhMatrixMode.invokeExact(GL_PROJECTION);
            mhPushMatrix.invokeExact();
            MATRIX_SCRATCH.clear();
            MATRIX_SCRATCH.put(projMat, 0, 16).flip();
            mhLoadMatrixFloat.invokeExact(MATRIX_SCRATCH);
            mhMatrixMode.invokeExact(GL_MODELVIEW);
            mhPushMatrix.invokeExact();
            MATRIX_SCRATCH.clear();
            MATRIX_SCRATCH.put(mvMat, 0, 16).flip();
            mhLoadMatrixFloat.invokeExact(MATRIX_SCRATCH);

            try {
                if (prevProg != 0) {
                    mhUseProgram.invokeExact(0);
                }
                mhDisableLighting.invokeExact();
                mhDisableFog.invokeExact();
                mhDisableTexture.invokeExact();
                mhEnableBlend.invokeExact();
                mhBlendFuncSeparate.invokeExact(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA,
                        GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
                mhEnableDepthTest.invokeExact();
                mhDepthMask.invokeExact(false);

                Tessellator t = Tessellator.instance;
                t.startDrawing(GL_LINES);
                int base = verts.position();
                for (int v = 0; v < vertCount; v++) {
                    int idx = base + v * 7;
                    t.setColorRGBA_F(verts.get(idx + 3), verts.get(idx + 4), verts.get(idx + 5), verts.get(idx + 6));
                    t.addVertex(verts.get(idx), verts.get(idx + 1), verts.get(idx + 2));
                }
                t.draw();
            } finally {
                mhMatrixMode.invokeExact(GL_PROJECTION);
                mhPopMatrix.invokeExact();
                mhMatrixMode.invokeExact(GL_MODELVIEW);
                mhPopMatrix.invokeExact();
                mhPopAttrib.invokeExact();
                if (prevProg != 0) {
                    mhUseProgram.invokeExact(prevProg);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ==================== 独立隐藏 SDL3 OpenGL 离屏上下文（为 SDL_GPU/Vulkan 提供真 GPU Skia 加速） ====================

    /**
     * 在 Angelica {@code SDL_GPU}（Vulkan / D3D12 / Metal）模式下创建的独立 1×1 隐藏 OpenGL 离屏上下文。
     * 仅由 Skia 原生 C++ {@code DirectContext.makeGL()} 使用，完全绕开 LWJGL3 空 GL 函数表，
     * 与主窗口的 {@code SDL_GPU} 交换链和管线零冲突。
     */
    public static final class HiddenSdlGlContext {
        private final long window;
        private final long glContext;
        private final MethodHandle mhMakeCurrent;
        private final MethodHandle mhDestroyContext;
        private final MethodHandle mhDestroyWindow;
        private boolean closed;

        HiddenSdlGlContext(long window, long glContext,
                           MethodHandle mhMakeCurrent,
                           MethodHandle mhDestroyContext,
                           MethodHandle mhDestroyWindow) {
            this.window = window;
            this.glContext = glContext;
            this.mhMakeCurrent = mhMakeCurrent;
            this.mhDestroyContext = mhDestroyContext;
            this.mhDestroyWindow = mhDestroyWindow;
        }

        public boolean makeCurrent() {
            if (closed || window == 0L || glContext == 0L) {
                return false;
            }
            try {
                return (boolean) mhMakeCurrent.invokeExact(window, glContext);
            } catch (Throwable ignored) {
                return false;
            }
        }

        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            try {
                boolean ignored = (boolean) mhMakeCurrent.invokeExact(0L, 0L);
            } catch (Throwable ignored) {
            }
            if (glContext != 0L) {
                try {
                    boolean ignored = (boolean) mhDestroyContext.invokeExact(glContext);
                } catch (Throwable ignored) {
                }
            }
            if (window != 0L) {
                try {
                    mhDestroyWindow.invokeExact(window);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 通过运行时已加载的 {@code org.lwjgl.sdl.SDLVideo} 创建一个 1×1 隐藏 OpenGL 窗口与上下文，
     * 供 Skia {@code DirectContext.makeGL()} 使用硬件 GPU 渲染（不再回退缓慢的 CPU 软光栅）。
     * 失败返回 {@code null}，调用方自动无缝回退 CPU 缓存光栅路径。
     */
    public static HiddenSdlGlContext createHiddenGlContext() {
        long win = 0L;
        long ctx = 0L;
        MethodHandle mhDestroyContext = null;
        MethodHandle mhDestroyWindow = null;
        try {
            Class<?> sdlVideo = Class.forName("org.lwjgl.sdl.SDLVideo");
            MethodHandles.Lookup lookup = MethodHandles.publicLookup();
            long flagHidden = sdlVideo.getField("SDL_WINDOW_HIDDEN").getLong(null);
            long flagOpenGl = sdlVideo.getField("SDL_WINDOW_OPENGL").getLong(null);
            int attrMajor = sdlVideo.getField("SDL_GL_CONTEXT_MAJOR_VERSION").getInt(null);
            int attrMinor = sdlVideo.getField("SDL_GL_CONTEXT_MINOR_VERSION").getInt(null);
            int attrProfileMask = sdlVideo.getField("SDL_GL_CONTEXT_PROFILE_MASK").getInt(null);
            int profileCore = sdlVideo.getField("SDL_GL_CONTEXT_PROFILE_CORE").getInt(null);

            MethodHandle mhSetAttr = lookup.findStatic(sdlVideo, "SDL_GL_SetAttribute",
                    MethodType.methodType(boolean.class, int.class, int.class));
            MethodHandle mhCreateWin = lookup.findStatic(sdlVideo, "SDL_CreateWindow",
                    MethodType.methodType(long.class, CharSequence.class, int.class, int.class, long.class));
            MethodHandle mhCreateCtx = lookup.findStatic(sdlVideo, "SDL_GL_CreateContext",
                    MethodType.methodType(long.class, long.class));
            MethodHandle mhMakeCurrent = lookup.findStatic(sdlVideo, "SDL_GL_MakeCurrent",
                    MethodType.methodType(boolean.class, long.class, long.class));
            mhDestroyContext = lookup.findStatic(sdlVideo, "SDL_GL_DestroyContext",
                    MethodType.methodType(boolean.class, long.class));
            mhDestroyWindow = lookup.findStatic(sdlVideo, "SDL_DestroyWindow",
                    MethodType.methodType(void.class, long.class));

            // 优先申请 OpenGL 3.3 Core Profile；失败则用默认配置重试一次
            boolean unused1 = (boolean) mhSetAttr.invokeExact(attrMajor, 3);
            boolean unused2 = (boolean) mhSetAttr.invokeExact(attrMinor, 3);
            boolean unused3 = (boolean) mhSetAttr.invokeExact(attrProfileMask, profileCore);
            win = (long) mhCreateWin.invokeExact((CharSequence) "MuoniumSkiaOffscreen", 1, 1, flagHidden | flagOpenGl);
            if (win != 0L) {
                ctx = (long) mhCreateCtx.invokeExact(win);
            }
            if (win == 0L || ctx == 0L) {
                if (win != 0L) {
                    mhDestroyWindow.invokeExact(win);
                    win = 0L;
                }
                boolean unused4 = (boolean) mhSetAttr.invokeExact(attrProfileMask, 0);
                win = (long) mhCreateWin.invokeExact((CharSequence) "MuoniumSkiaOffscreen", 1, 1, flagHidden | flagOpenGl);
                if (win != 0L) {
                    ctx = (long) mhCreateCtx.invokeExact(win);
                }
            }
            if (win == 0L || ctx == 0L) {
                if (win != 0L) {
                    mhDestroyWindow.invokeExact(win);
                }
                return null;
            }
            if (!(boolean) mhMakeCurrent.invokeExact(win, ctx)) {
                boolean unused5 = (boolean) mhDestroyContext.invokeExact(ctx);
                mhDestroyWindow.invokeExact(win);
                return null;
            }
            return new HiddenSdlGlContext(win, ctx, mhMakeCurrent, mhDestroyContext, mhDestroyWindow);
        } catch (Throwable t) {
            if (ctx != 0L && mhDestroyContext != null) {
                try {
                    boolean unused = (boolean) mhDestroyContext.invokeExact(ctx);
                } catch (Throwable ignored) {
                }
            }
            if (win != 0L && mhDestroyWindow != null) {
                try {
                    mhDestroyWindow.invokeExact(win);
                } catch (Throwable ignored) {
                }
            }
            System.out.println("[MuoniumPlayer/SDLGPU] 创建独立 GPU Skia 离屏上下文失败，将回退 CPU 光栅: " + t);
            return null;
        }
    }

    // ==================== CPU 光栅纹理表（SDL_GPU 模式下供 SkijaImages 采样） ====================

    public static int genRasterTextureId() {
        return NEXT_RASTER_TEX_ID.getAndIncrement();
    }

    public static void bindRasterTexture(int target, int texture) {
        if (target == GL_TEXTURE_2D) {
            boundRasterTexId = texture;
        }
    }

    public static void deleteRasterTexture(int textureId) {
        if (textureId <= 0) return;
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.remove(textureId);
            if (rt != null) {
                rt.closeImage();
            }
            if (boundRasterTexId == textureId) {
                boundRasterTexId = 0;
            }
        }
    }

    public static void rasterTexImage2D(int target, int level, int width, int height,
                                        int format, IntBuffer pixels) {
        if (target != GL_TEXTURE_2D || level != 0 || boundRasterTexId <= 0 || width <= 0 || height <= 0) {
            return;
        }
        boolean isBgra = (format == GL_BGRA);
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.computeIfAbsent(boundRasterTexId, k -> new RasterTexture());
            int byteSize = width * height * 4;
            if (rt.pixels == null || rt.pixels.length != byteSize || rt.width != width || rt.height != height) {
                rt.closeImage();
                rt.pixels = new byte[byteSize];
                rt.width = width;
                rt.height = height;
            }
            rt.bgra = isBgra;
            if (pixels != null) {
                copyIntsToBytes(pixels, rt.pixels, 0, width * height);
            }
            rt.dirty = true;
        }
    }

    public static void rasterTexImage2D(int target, int level, int width, int height,
                                        int format, ByteBuffer pixels) {
        if (target != GL_TEXTURE_2D || level != 0 || boundRasterTexId <= 0 || width <= 0 || height <= 0) {
            return;
        }
        boolean isBgra = (format == GL_BGRA);
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.computeIfAbsent(boundRasterTexId, k -> new RasterTexture());
            int byteSize = width * height * 4;
            if (rt.pixels == null || rt.pixels.length != byteSize || rt.width != width || rt.height != height) {
                rt.closeImage();
                rt.pixels = new byte[byteSize];
                rt.width = width;
                rt.height = height;
            }
            rt.bgra = isBgra;
            if (pixels != null) {
                ByteBuffer dup = pixels.duplicate();
                int len = Math.min(byteSize, dup.remaining());
                dup.get(rt.pixels, 0, len);
            }
            rt.dirty = true;
        }
    }

    public static void rasterTexSubImage2D(int target, int level, int xOffset, int yOffset,
                                           int width, int height, int format, IntBuffer pixels) {
        if (target != GL_TEXTURE_2D || level != 0 || boundRasterTexId <= 0
                || pixels == null || width <= 0 || height <= 0) {
            return;
        }
        boolean isBgra = (format == GL_BGRA);
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.get(boundRasterTexId);
            if (rt == null || rt.pixels == null || rt.width <= 0 || rt.height <= 0) {
                return;
            }
            rt.bgra = isBgra;
            int srcPos = pixels.position();
            int avail = pixels.remaining();
            int copyW = Math.min(width, rt.width - xOffset);
            int copyH = Math.min(height, rt.height - yOffset);
            if (copyW <= 0 || copyH <= 0 || xOffset < 0 || yOffset < 0) {
                return;
            }
            for (int row = 0; row < copyH; row++) {
                int srcRowOff = row * width;
                int count = Math.min(copyW, avail - srcRowOff);
                if (count <= 0) break;
                int dstByteOff = ((yOffset + row) * rt.width + xOffset) * 4;
                copyIntsSliceToBytes(pixels, srcPos + srcRowOff, rt.pixels, dstByteOff, count);
            }
            rt.dirty = true;
        }
    }

    public static void rasterTexSubImage2D(int target, int level, int xOffset, int yOffset,
                                           int width, int height, int format, ByteBuffer pixels) {
        if (target != GL_TEXTURE_2D || level != 0 || boundRasterTexId <= 0
                || pixels == null || width <= 0 || height <= 0) {
            return;
        }
        boolean isBgra = (format == GL_BGRA);
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.get(boundRasterTexId);
            if (rt == null || rt.pixels == null || rt.width <= 0 || rt.height <= 0) {
                return;
            }
            rt.bgra = isBgra;
            int copyW = Math.min(width, rt.width - xOffset);
            int copyH = Math.min(height, rt.height - yOffset);
            if (copyW <= 0 || copyH <= 0 || xOffset < 0 || yOffset < 0) {
                return;
            }
            ByteBuffer dup = pixels.duplicate();
            int basePos = dup.position();
            for (int row = 0; row < copyH; row++) {
                int srcOff = basePos + row * width * 4;
                int bytes = copyW * 4;
                if (srcOff + bytes > dup.limit()) break;
                dup.position(srcOff);
                dup.get(rt.pixels, ((yOffset + row) * rt.width + xOffset) * 4, bytes);
            }
            rt.dirty = true;
        }
    }

    /**
     * 供 {@code SkijaImages.wrap(int, int, int)} 在 {@code SDL_GPU} 模式下调用：
     * 从 CPU 光栅纹理表返回（或刷新）Skia {@link Image}，不触碰 OpenGL。
     */
    public static Image wrapRasterImage(int glId, int width, int height) {
        if (glId <= 0) {
            return null;
        }
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.get(glId);
            if (rt == null || rt.pixels == null || rt.width <= 0 || rt.height <= 0) {
                return null;
            }
            if (!rt.dirty && rt.cachedImage != null) {
                return rt.cachedImage;
            }
            rt.closeImage();
            try {
                ColorType colorType = rt.bgra ? ColorType.BGRA_8888 : ColorType.RGBA_8888;
                ImageInfo info = new ImageInfo(rt.width, rt.height, colorType,
                        ColorAlphaType.UNPREMUL, ColorSpace.getSRGB());
                rt.cachedImage = Image.makeRasterFromBytes(info, rt.pixels, (long) rt.width * 4L);
                rt.dirty = false;
                return rt.cachedImage;
            } catch (Throwable t) {
                System.err.println("[MuoniumPlayer/SDLGPU] 包装光栅纹理失败 id=" + glId + ": " + t);
                return null;
            }
        }
    }

    public static void invalidateRasterImage(int glId) {
        if (!sdlGpuActive || glId <= 0) {
            return;
        }
        synchronized (RASTER_TEXTURES) {
            RasterTexture rt = RASTER_TEXTURES.get(glId);
            if (rt != null) {
                rt.closeImage();
                rt.dirty = true;
            }
        }
    }

    public static void clearRasterImages() {
        synchronized (RASTER_TEXTURES) {
            for (RasterTexture rt : RASTER_TEXTURES.values()) {
                rt.closeImage();
            }
            RASTER_TEXTURES.clear();
            boundRasterTexId = 0;
        }
    }

    private static void copyIntsToBytes(IntBuffer src, byte[] dst, int dstByteOff, int count) {
        copyIntsSliceToBytes(src, src.position(), dst, dstByteOff, Math.min(count, src.remaining()));
    }

    /** 将 0xAARRGGBB int 按小端序写入 BGRA 字节序列（B, G, R, A），直接匹配 Skia BGRA_8888。 */
    private static void copyIntsSliceToBytes(IntBuffer src, int srcStart, byte[] dst, int dstByteOff, int count) {
        int out = dstByteOff;
        for (int i = 0; i < count; i++) {
            int v = src.get(srcStart + i);
            dst[out] = (byte) (v & 0xFF);
            dst[out + 1] = (byte) ((v >>> 8) & 0xFF);
            dst[out + 2] = (byte) ((v >>> 16) & 0xFF);
            dst[out + 3] = (byte) ((v >>> 24) & 0xFF);
            out += 4;
        }
    }

    private static RuntimeException propagate(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new RuntimeException(t);
    }
}
