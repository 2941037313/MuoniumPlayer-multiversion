package com.muoniumplayer.render.skija;

import com.muoniumplayer.mixin.MinecraftAccessor;
import io.github.humbleui.skija.BackendRenderTarget;
import io.github.humbleui.skija.Canvas;
import io.github.humbleui.skija.ColorSpace;
import io.github.humbleui.skija.ColorType;
import io.github.humbleui.skija.DirectContext;
import io.github.humbleui.skija.FramebufferFormat;
import io.github.humbleui.skija.Image;
import io.github.humbleui.skija.ImageInfo;
import io.github.humbleui.skija.Surface;
import io.github.humbleui.skija.SurfaceOrigin;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * Skia 宿主层（GTNH 1.7.10 / LWJGL 3 + Angelica 1.x & 2.x 兼容版）。
 *
 * <p>同时适配 OpenGL Core Profile（GTNH 2.9.0 Angelica 2.2+ 默认）与 Compatibility Profile
 * （GTNH 2.8.x Angelica 1.x / 原版 1.7.10）：所有底层 GL 状态查询与还原全部通过 {@link RawGL}
 * 直达真实驱动，绝不经由 Angelica 的 {@code GLSMRedirector}/{@code GLStateManager} 缓存，
 * 避免 Skia 原生 C++ 改写 OpenGL 状态后还原调用被软件缓存误判为无操作而导致黑屏。</p>
 */
@Lwjgl3Aware
public final class SkijaHost {

    private static final String TAG = "[MuoniumPlayer/SkijaHost] ";
    private static final boolean DEBUG_DRAW_DIRECT = Boolean.getBoolean("muonium.skija.drawDirect");
    private static final boolean LEGACY_OFFSCREEN = Boolean.getBoolean("muonium.skija.legacyOffscreen");
    private static final long RESUME_INTERVAL_NANOS = 20L * 1_000_000_000L;

    private static DirectContext context;
    private static boolean disabled;
    private static long resumeAtNanos;
    private static int resumeAttempts;
    private static String suspendReason;
    private static boolean coreProfile;
    private static boolean profileDetected;

    private static Surface offscreen;
    private static int offscreenWidth;
    private static int offscreenHeight;

    private static int ownedFbo;
    private static int ownedTexture;
    private static int ownedDepthStencil;
    private static boolean offscreenOwned;

    private static boolean ownedOffscreenDecided;
    private static boolean ownedOffscreenDecision;

    private static boolean inFrame;
    private static Canvas canvas;
    private static int savedFbo;
    private static final int[] SAVED_VIEWPORT = new int[4];
    private static int frameGuiWidth;
    private static int frameGuiHeight;
    private static double frameGuiScale = 1.0;

    private static float lastImmediateBackdropFrameTime = Float.NaN;
    private static BackendRenderTarget directTarget;
    private static Surface directSurface;

    private SkijaHost() {
    }

    public static boolean isAvailable() {
        return !disabled;
    }

    private static boolean useOwnedOffscreen() {
        if (LEGACY_OFFSCREEN) {
            return false;
        }
        if (!ownedOffscreenDecided) {
            ownedOffscreenDecision = !SkijaNatives.mappedPlatform().startsWith("windows");
            ownedOffscreenDecided = true;
        }
        return ownedOffscreenDecision;
    }

    private static void detectGlProfileOnce() {
        if (profileDetected) {
            return;
        }
        profileDetected = true;
        coreProfile = RawGL.isCoreProfile();
    }

    private static float partialTickOf(Minecraft client) {
        try {
            net.minecraft.util.Timer timer = ((MinecraftAccessor) client).muonium$getTimer();
            return timer != null ? timer.renderPartialTicks : 0f;
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    public static Canvas beginFrame() {
        com.muoniumplayer.core.lyrics3d.WorldLyricsRenderer.releaseIdleResources();
        if (inFrame) {
            return null;
        }
        if (disabled) {
            maybeResume();
            if (disabled) {
                return null;
            }
        }
        try {
            Minecraft client = Minecraft.getMinecraft();
            if (client == null) {
                return null;
            }
            int pixelWidth = client.displayWidth;
            int pixelHeight = client.displayHeight;
            if (pixelWidth <= 0 || pixelHeight <= 0) {
                return null;
            }
            ScaledResolution sr = new ScaledResolution(client, pixelWidth, pixelHeight);
            int guiWidth = sr.getScaledWidth();
            int guiHeight = sr.getScaledHeight();
            if (guiWidth <= 0 || guiHeight <= 0) {
                return null;
            }

            if (!SkijaNatives.ensureLoaded()) {
                fail("Skija 原生库不可用: " + SkijaNatives.failure(), null);
                return null;
            }
            if (context == null) {
                detectGlProfileOnce();
                try {
                    context = DirectContext.makeGL();
                } catch (Throwable makeGlThrew) {
                    fail("DirectContext.makeGL() 抛异常（Skia 装配不出当前 GL 上下文）: " + makeGlThrew, makeGlThrew);
                    return null;
                }
                if (context == null) {
                    fail("DirectContext.makeGL() 返回 null", null);
                    return null;
                }
                log("DirectContext 创建成功 (profile=" + (coreProfile ? "CORE" : "COMPAT") + ")");
                try {
                    log("GL 身份: " + RawGL.glGetString(RawGL.GL_VERSION)
                            + " | " + RawGL.glGetString(RawGL.GL_VENDOR)
                            + " | " + RawGL.glGetString(RawGL.GL_RENDERER));
                } catch (Throwable ignored) {
                }
            }

            savedFbo = RawGL.glGetInteger(RawGL.GL_DRAW_FRAMEBUFFER_BINDING);
            RawGL.glGetIntegerv(RawGL.GL_VIEWPORT, SAVED_VIEWPORT);
            // 先完整拍摄原始驱动状态，再跑 GlassBackdrop（即使 GlassBackdrop 修改状态或抛错也能完整复原）
            SNAPSHOT.capture(coreProfile, savedFbo);

            float frameTime = partialTickOf(client);
            if (frameTime != lastImmediateBackdropFrameTime) {
                GlassBackdrop.captureNow(savedFbo, pixelWidth, pixelHeight, false);
                lastImmediateBackdropFrameTime = frameTime;
            }

            context.resetAll();
            resetPixelUnpackLayout();

            frameGuiWidth = guiWidth;
            frameGuiHeight = guiHeight;
            frameGuiScale = (double) pixelWidth / (double) guiWidth;

            if (DEBUG_DRAW_DIRECT) {
                canvas = beginDirect(pixelWidth, pixelHeight);
            } else {
                canvas = beginOffscreen(pixelWidth, pixelHeight);
            }
            if (canvas == null) {
                restoreMinecraftState();
                return null;
            }

            canvas.save();
            float scale = (float) pixelWidth / (float) guiWidth;
            canvas.scale(scale, scale);

            inFrame = true;
            SkijaGfx.beginFrame();
            SkijaClip.resetFrame();
            return canvas;
        } catch (Throwable t) {
            inFrame = false;
            canvas = null;
            try {
                closeDirect();
            } finally {
                restoreMinecraftState();
            }
            fail("beginFrame 失败", t);
            return null;
        }
    }

    private static void resetPixelUnpackLayout() {
        RawGL.glBindBuffer(RawGL.GL_PIXEL_UNPACK_BUFFER, 0);
        RawGL.glPixelStorei(RawGL.GL_UNPACK_ROW_LENGTH, 0);
        RawGL.glPixelStorei(RawGL.GL_UNPACK_SKIP_PIXELS, 0);
        RawGL.glPixelStorei(RawGL.GL_UNPACK_SKIP_ROWS, 0);
        RawGL.glPixelStorei(RawGL.GL_UNPACK_ALIGNMENT, 4);
    }

    private static Canvas beginOffscreen(int pixelWidth, int pixelHeight) {
        boolean wantOwned = useOwnedOffscreen();
        if (offscreen == null || offscreenWidth != pixelWidth || offscreenHeight != pixelHeight
                || wantOwned != offscreenOwned) {
            closeOffscreen();
            if (wantOwned) {
                offscreen = wrapOwnedOffscreen(pixelWidth, pixelHeight);
            }
            if (offscreen == null) {
                offscreen = Surface.makeRenderTarget(context, false,
                        ImageInfo.makeN32Premul(pixelWidth, pixelHeight));
                if (offscreen == null) {
                    fail("Surface.makeRenderTarget 返回 null（" + pixelWidth + "x" + pixelHeight + "）", null);
                    return null;
                }
                offscreenOwned = false;
                log("离屏目标（Skia 自管）已建立 " + pixelWidth + "x" + pixelHeight);
            }
            offscreenWidth = pixelWidth;
            offscreenHeight = pixelHeight;
        }
        Canvas c = offscreen.getCanvas();
        if (offscreenOwned) {
            clearOwnedOffscreenRaw();
        }
        c.clear(0x00000000);
        return c;
    }

    private static Surface wrapOwnedOffscreen(int pixelWidth, int pixelHeight) {
        try {
            ownedTexture = RawGL.glGenTextures();
            RawGL.glBindTexture(RawGL.GL_TEXTURE_2D, ownedTexture);
            RawGL.glTexParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_MIN_FILTER, RawGL.GL_LINEAR);
            RawGL.glTexParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_MAG_FILTER, RawGL.GL_LINEAR);
            RawGL.glTexParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_WRAP_S, RawGL.GL_CLAMP_TO_EDGE);
            RawGL.glTexParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_WRAP_T, RawGL.GL_CLAMP_TO_EDGE);
            RawGL.glTexImage2D(RawGL.GL_TEXTURE_2D, 0, RawGL.GL_RGBA8, pixelWidth, pixelHeight, 0,
                    RawGL.GL_RGBA, RawGL.GL_UNSIGNED_BYTE, (ByteBuffer) null);

            ownedDepthStencil = RawGL.glGenRenderbuffers();
            RawGL.glBindRenderbuffer(RawGL.GL_RENDERBUFFER, ownedDepthStencil);
            RawGL.glRenderbufferStorage(RawGL.GL_RENDERBUFFER, RawGL.GL_DEPTH24_STENCIL8, pixelWidth, pixelHeight);

            ownedFbo = RawGL.glGenFramebuffers();
            RawGL.glBindFramebuffer(RawGL.GL_FRAMEBUFFER, ownedFbo);
            RawGL.glFramebufferTexture2D(RawGL.GL_FRAMEBUFFER, RawGL.GL_COLOR_ATTACHMENT0,
                    RawGL.GL_TEXTURE_2D, ownedTexture, 0);
            RawGL.glFramebufferRenderbuffer(RawGL.GL_FRAMEBUFFER, RawGL.GL_DEPTH_STENCIL_ATTACHMENT,
                    RawGL.GL_RENDERBUFFER, ownedDepthStencil);
            int fboStatus = RawGL.glCheckFramebufferStatus(RawGL.GL_FRAMEBUFFER);
            boolean complete = fboStatus == RawGL.GL_FRAMEBUFFER_COMPLETE;
            RawGL.glBindRenderbuffer(RawGL.GL_RENDERBUFFER, 0);
            if (!complete) {
                log("自持 FBO 不完整（0x" + Integer.toHexString(fboStatus) + "），回退 Skia 自管目标");
                destroyOwnedOffscreenGl();
                return null;
            }
            BackendRenderTarget target = BackendRenderTarget.makeGL(pixelWidth, pixelHeight,
                    0, 8, ownedFbo, FramebufferFormat.GR_GL_RGBA8);
            Surface s = Surface.wrapBackendRenderTarget(context, target, SurfaceOrigin.BOTTOM_LEFT,
                    ColorType.RGBA_8888, ColorSpace.getSRGB());
            if (s == null) {
                target.close();
                destroyOwnedOffscreenGl();
                return null;
            }
            offscreenOwned = true;
            log("离屏目标（自持 FBO）已建立 " + pixelWidth + "x" + pixelHeight);
            return s;
        } catch (Throwable t) {
            log("自持离屏目标建立异常，回退 Skia 自管目标: " + t);
            destroyOwnedOffscreenGl();
            return null;
        }
    }

    private static void clearOwnedOffscreenRaw() {
        float[] previousClearColor = new float[4];
        RawGL.glGetFloatv(RawGL.GL_COLOR_CLEAR_VALUE, previousClearColor);
        RawGL.glBindFramebuffer(RawGL.GL_FRAMEBUFFER, ownedFbo);
        RawGL.glDisable(RawGL.GL_SCISSOR_TEST);
        RawGL.glColorMask(true, true, true, true);
        RawGL.glClearColor(0f, 0f, 0f, 0f);
        RawGL.glClear(RawGL.GL_COLOR_BUFFER_BIT);
        RawGL.glClearColor(previousClearColor[0], previousClearColor[1],
                previousClearColor[2], previousClearColor[3]);
    }

    private static void destroyOwnedOffscreenGl() {
        if (ownedFbo != 0) {
            RawGL.glDeleteFramebuffers(ownedFbo);
            ownedFbo = 0;
        }
        if (ownedDepthStencil != 0) {
            RawGL.glDeleteRenderbuffers(ownedDepthStencil);
            ownedDepthStencil = 0;
        }
        if (ownedTexture != 0) {
            RawGL.glDeleteTextures(ownedTexture);
            ownedTexture = 0;
        }
        offscreenOwned = false;
    }

    private static Canvas beginDirect(int pixelWidth, int pixelHeight) {
        BackendRenderTarget target = BackendRenderTarget.makeGL(
                pixelWidth, pixelHeight, 0, 0, savedFbo, FramebufferFormat.GR_GL_RGBA8);
        Surface s = Surface.wrapBackendRenderTarget(context, target, SurfaceOrigin.BOTTOM_LEFT,
                ColorType.RGBA_8888, ColorSpace.getSRGB());
        if (s == null) {
            target.close();
            fail("直连模式 wrapBackendRenderTarget 返回 null", null);
            return null;
        }
        directTarget = target;
        directSurface = s;
        return s.getCanvas();
    }

    public static void endFrame() {
        if (!inFrame) {
            return;
        }
        inFrame = false;
        try {
            GlassEdgeBatch.abandonIfOpen();
            SkijaGfx.restoreDepthTo(0);
            SkijaGfx.endFrame();
            SkijaClip.resetFrame();
            canvas.restore();
            if (DEBUG_DRAW_DIRECT) {
                context.flushAndSubmit(directSurface);
            } else {
                composite();
            }
        } catch (Throwable t) {
            fail("endFrame 失败", t);
        } finally {
            canvas = null;
            try {
                closeDirect();
            } finally {
                restoreMinecraftState();
            }
        }
    }

    private static void composite() {
        context.flush(offscreen);
        try (Image snapshot = offscreen.makeImageSnapshot();
             BackendRenderTarget mcTarget = BackendRenderTarget.makeGL(
                     offscreenWidth, offscreenHeight, 0, 0, savedFbo,
                     FramebufferFormat.GR_GL_RGBA8);
             Surface mcSurface = Surface.wrapBackendRenderTarget(context, mcTarget,
                     SurfaceOrigin.BOTTOM_LEFT, ColorType.RGBA_8888, ColorSpace.getSRGB())) {
            if (snapshot == null || mcSurface == null) {
                return;
            }
            mcSurface.getCanvas().drawImage(snapshot, 0f, 0f);
            context.flushAndSubmit(mcSurface);
        }
    }

    /**
     * 完整驱动层 OpenGL 状态快照（全部经由 {@link RawGL}，绕过 Angelica 软件缓存）。
     *
     * <p>覆盖 Skia Ganesh GL 后端与 Angelica 2.x FFP Core Profile 模拟所依赖的全部状态：
     * FBO / ReadBuffer / DrawBuffers / Renderbuffer、真实 GLSL Program ID、VAO、VBO/EBO/PBO、
     * 索引化 UBO 绑定槽（含 Angelica {@code FFPUniformBlock} 槽 0）、纹理单元与采样器、
     * 混合方程与常量色、深度、剔除、裁剪、正反双面模板、颜色掩码、清屏色、光栅化开关与
     * PixelStore 解包/打包参数。</p>
     */
    private static final class GlSnapshot {
        private static final int MAX_UNITS = 16;
        private static final int MAX_UBO_SLOTS = 8;
        private static final int MAX_DRAW_BUFFERS = 8;

        private boolean limitsQueried;
        private int unitCount = 12;
        private int uboSlotCount;
        private int maxDrawBuffers = 1;

        private boolean valid;
        private boolean capturedCoreProfile;
        private int drawFramebuffer;
        private int readFramebuffer;
        private int readBuffer;
        private int renderbuffer;
        private int drawBufferCount;
        private final int[] drawBuffers = new int[MAX_DRAW_BUFFERS];

        private int program;
        private int vertexArray;
        private int arrayBuffer;
        private int elementArrayBuffer;
        private int pixelUnpackBuffer;
        private int pixelPackBuffer;
        private int uniformBuffer;
        private final int[] uboBuffers = new int[MAX_UBO_SLOTS];
        private final long[] uboStarts = new long[MAX_UBO_SLOTS];
        private final long[] uboSizes = new long[MAX_UBO_SLOTS];

        private int activeTexture;
        private final int[] boundTextures = new int[MAX_UNITS];
        private final int[] boundSamplers = new int[MAX_UNITS];
        private final boolean[] texture2dEnabled = new boolean[MAX_UNITS];

        private boolean blend;
        private int blendSrcRgb;
        private int blendDstRgb;
        private int blendSrcAlpha;
        private int blendDstAlpha;
        private int blendEquationRgb;
        private int blendEquationAlpha;
        private final float[] blendColor = new float[4];

        private boolean depthTest;
        private boolean depthMask;
        private int depthFunc;
        private final float[] depthRange = new float[2];

        private boolean cull;
        private int cullFaceMode;
        private int frontFace;

        private boolean scissor;
        private final int[] scissorBox = new int[4];

        private boolean stencilTest;
        private int stencilWriteMaskFront;
        private int stencilFuncFront;
        private int stencilRefFront;
        private int stencilValueMaskFront;
        private int stencilFailFront;
        private int stencilPassDepthFailFront;
        private int stencilPassDepthPassFront;
        private int stencilWriteMaskBack;
        private int stencilFuncBack;
        private int stencilRefBack;
        private int stencilValueMaskBack;
        private int stencilFailBack;
        private int stencilPassDepthFailBack;
        private int stencilPassDepthPassBack;

        private final int[] colorMask = new int[4];
        private final float[] clearColor = new float[4];

        private boolean polygonOffsetFill;
        private final float[] polygonOffset = new float[2];
        private final int[] polygonMode = new int[2];

        private boolean colorLogicOp;
        private int logicOpMode;

        private boolean dither;
        private boolean multisample;
        private boolean sampleAlphaToCoverage;
        private boolean framebufferSrgb;
        private boolean primitiveRestart;
        private boolean programPointSize;
        private boolean rasterizerDiscard;

        private boolean alphaTest;
        private int alphaFunc;
        private float alphaRef;

        private int unpackRowLength;
        private int unpackSkipPixels;
        private int unpackSkipRows;
        private int unpackAlignment;
        private int packRowLength;
        private int packAlignment;

        private void queryLimitsOnce() {
            if (limitsQueried) {
                return;
            }
            limitsQueried = true;
            try {
                int maxUnits = RawGL.glGetInteger(RawGL.GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS);
                if (maxUnits > 0) {
                    unitCount = Math.min(MAX_UNITS, maxUnits);
                }
            } catch (Throwable ignored) {
                unitCount = 12;
            }
            if (RawGL.hasUniformBuffers()) {
                try {
                    int maxUbo = RawGL.glGetInteger(RawGL.GL_MAX_UNIFORM_BUFFER_BINDINGS);
                    if (maxUbo > 0) {
                        uboSlotCount = Math.min(MAX_UBO_SLOTS, maxUbo);
                    }
                } catch (Throwable ignored) {
                    uboSlotCount = 0;
                }
            }
            try {
                int maxDb = RawGL.glGetInteger(RawGL.GL_MAX_DRAW_BUFFERS);
                if (maxDb > 0) {
                    maxDrawBuffers = Math.min(MAX_DRAW_BUFFERS, maxDb);
                }
            } catch (Throwable ignored) {
                maxDrawBuffers = 1;
            }
            while (RawGL.glGetError() != RawGL.GL_NO_ERROR) {
                // drain any limit probe error
            }
        }

        void capture(boolean isCore, int currentDrawFbo) {
            valid = false;
            capturedCoreProfile = isCore;
            queryLimitsOnce();

            drawFramebuffer = currentDrawFbo;
            readFramebuffer = RawGL.glGetInteger(RawGL.GL_READ_FRAMEBUFFER_BINDING);
            readBuffer = RawGL.glGetInteger(RawGL.GL_READ_BUFFER);
            renderbuffer = RawGL.glGetInteger(RawGL.GL_RENDERBUFFER_BINDING);
            if (currentDrawFbo == 0) {
                drawBufferCount = 1;
                drawBuffers[0] = RawGL.glGetInteger(RawGL.GL_DRAW_BUFFER);
            } else {
                drawBufferCount = maxDrawBuffers;
                for (int i = 0; i < drawBufferCount; i++) {
                    drawBuffers[i] = RawGL.glGetInteger(RawGL.GL_DRAW_BUFFER0 + i);
                }
            }

            program = RawGL.glGetInteger(RawGL.GL_CURRENT_PROGRAM);
            vertexArray = RawGL.hasVertexArrays() ? RawGL.glGetInteger(RawGL.GL_VERTEX_ARRAY_BINDING) : 0;
            arrayBuffer = RawGL.glGetInteger(RawGL.GL_ARRAY_BUFFER_BINDING);
            elementArrayBuffer = RawGL.glGetInteger(RawGL.GL_ELEMENT_ARRAY_BUFFER_BINDING);
            pixelUnpackBuffer = RawGL.glGetInteger(RawGL.GL_PIXEL_UNPACK_BUFFER_BINDING);
            pixelPackBuffer = RawGL.glGetInteger(RawGL.GL_PIXEL_PACK_BUFFER_BINDING);

            if (uboSlotCount > 0) {
                uniformBuffer = RawGL.glGetInteger(RawGL.GL_UNIFORM_BUFFER_BINDING);
                for (int i = 0; i < uboSlotCount; i++) {
                    int buf = RawGL.glGetIntegeri(RawGL.GL_UNIFORM_BUFFER_BINDING, i);
                    uboBuffers[i] = buf;
                    if (buf != 0) {
                        uboStarts[i] = RawGL.glGetInteger64i(RawGL.GL_UNIFORM_BUFFER_START, i);
                        uboSizes[i] = RawGL.glGetInteger64i(RawGL.GL_UNIFORM_BUFFER_SIZE, i);
                    } else {
                        uboStarts[i] = 0L;
                        uboSizes[i] = 0L;
                    }
                }
            }

            boolean samplers = RawGL.hasSamplerObjects();
            activeTexture = RawGL.glGetInteger(RawGL.GL_ACTIVE_TEXTURE);
            for (int unit = 0; unit < unitCount; unit++) {
                RawGL.glActiveTexture(RawGL.GL_TEXTURE0 + unit);
                boundTextures[unit] = RawGL.glGetInteger(RawGL.GL_TEXTURE_BINDING_2D);
                boundSamplers[unit] = samplers ? RawGL.glGetInteger(RawGL.GL_SAMPLER_BINDING) : 0;
                if (!isCore) {
                    texture2dEnabled[unit] = RawGL.glIsEnabled(RawGL.GL_TEXTURE_2D);
                }
            }
            RawGL.glActiveTexture(activeTexture);

            blend = RawGL.glIsEnabled(RawGL.GL_BLEND);
            blendSrcRgb = RawGL.glGetInteger(RawGL.GL_BLEND_SRC_RGB);
            blendDstRgb = RawGL.glGetInteger(RawGL.GL_BLEND_DST_RGB);
            blendSrcAlpha = RawGL.glGetInteger(RawGL.GL_BLEND_SRC_ALPHA);
            blendDstAlpha = RawGL.glGetInteger(RawGL.GL_BLEND_DST_ALPHA);
            blendEquationRgb = RawGL.glGetInteger(RawGL.GL_BLEND_EQUATION_RGB);
            blendEquationAlpha = RawGL.glGetInteger(RawGL.GL_BLEND_EQUATION_ALPHA);
            RawGL.glGetFloatv(RawGL.GL_BLEND_COLOR, blendColor);

            depthTest = RawGL.glIsEnabled(RawGL.GL_DEPTH_TEST);
            depthMask = RawGL.glGetInteger(RawGL.GL_DEPTH_WRITEMASK) != 0;
            depthFunc = RawGL.glGetInteger(RawGL.GL_DEPTH_FUNC);
            RawGL.glGetFloatv(RawGL.GL_DEPTH_RANGE, depthRange);

            cull = RawGL.glIsEnabled(RawGL.GL_CULL_FACE);
            cullFaceMode = RawGL.glGetInteger(RawGL.GL_CULL_FACE_MODE);
            frontFace = RawGL.glGetInteger(RawGL.GL_FRONT_FACE);

            scissor = RawGL.glIsEnabled(RawGL.GL_SCISSOR_TEST);
            RawGL.glGetIntegerv(RawGL.GL_SCISSOR_BOX, scissorBox);

            stencilTest = RawGL.glIsEnabled(RawGL.GL_STENCIL_TEST);
            stencilWriteMaskFront = RawGL.glGetInteger(RawGL.GL_STENCIL_WRITEMASK);
            stencilFuncFront = RawGL.glGetInteger(RawGL.GL_STENCIL_FUNC);
            stencilRefFront = RawGL.glGetInteger(RawGL.GL_STENCIL_REF);
            stencilValueMaskFront = RawGL.glGetInteger(RawGL.GL_STENCIL_VALUE_MASK);
            stencilFailFront = RawGL.glGetInteger(RawGL.GL_STENCIL_FAIL);
            stencilPassDepthFailFront = RawGL.glGetInteger(RawGL.GL_STENCIL_PASS_DEPTH_FAIL);
            stencilPassDepthPassFront = RawGL.glGetInteger(RawGL.GL_STENCIL_PASS_DEPTH_PASS);

            stencilWriteMaskBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_WRITEMASK);
            stencilFuncBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_FUNC);
            stencilRefBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_REF);
            stencilValueMaskBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_VALUE_MASK);
            stencilFailBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_FAIL);
            stencilPassDepthFailBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_PASS_DEPTH_FAIL);
            stencilPassDepthPassBack = RawGL.glGetInteger(RawGL.GL_STENCIL_BACK_PASS_DEPTH_PASS);

            RawGL.glGetIntegerv(RawGL.GL_COLOR_WRITEMASK, colorMask);
            RawGL.glGetFloatv(RawGL.GL_COLOR_CLEAR_VALUE, clearColor);

            polygonOffsetFill = RawGL.glIsEnabled(RawGL.GL_POLYGON_OFFSET_FILL);
            polygonOffset[0] = RawGL.glGetFloat(RawGL.GL_POLYGON_OFFSET_FACTOR);
            polygonOffset[1] = RawGL.glGetFloat(RawGL.GL_POLYGON_OFFSET_UNITS);
            polygonMode[0] = RawGL.GL_FILL;
            polygonMode[1] = RawGL.GL_FILL;
            RawGL.glGetIntegerv(RawGL.GL_POLYGON_MODE, polygonMode);

            colorLogicOp = RawGL.glIsEnabled(RawGL.GL_COLOR_LOGIC_OP);
            logicOpMode = RawGL.glGetInteger(RawGL.GL_LOGIC_OP_MODE);

            dither = RawGL.glIsEnabled(RawGL.GL_DITHER);
            multisample = RawGL.glIsEnabled(RawGL.GL_MULTISAMPLE);
            sampleAlphaToCoverage = RawGL.glIsEnabled(RawGL.GL_SAMPLE_ALPHA_TO_COVERAGE);
            framebufferSrgb = RawGL.hasFramebufferSrgb() && RawGL.glIsEnabled(RawGL.GL_FRAMEBUFFER_SRGB);
            primitiveRestart = RawGL.hasOpenGL31() && RawGL.glIsEnabled(RawGL.GL_PRIMITIVE_RESTART);
            programPointSize = RawGL.hasOpenGL32() && RawGL.glIsEnabled(RawGL.GL_PROGRAM_POINT_SIZE);
            rasterizerDiscard = RawGL.hasOpenGL30() && RawGL.glIsEnabled(RawGL.GL_RASTERIZER_DISCARD);

            if (!isCore) {
                alphaTest = RawGL.glIsEnabled(RawGL.GL_ALPHA_TEST);
                alphaFunc = RawGL.glGetInteger(RawGL.GL_ALPHA_TEST_FUNC);
                alphaRef = RawGL.glGetFloat(RawGL.GL_ALPHA_TEST_REF);
            }

            unpackRowLength = RawGL.glGetInteger(RawGL.GL_UNPACK_ROW_LENGTH);
            unpackSkipPixels = RawGL.glGetInteger(RawGL.GL_UNPACK_SKIP_PIXELS);
            unpackSkipRows = RawGL.glGetInteger(RawGL.GL_UNPACK_SKIP_ROWS);
            unpackAlignment = RawGL.glGetInteger(RawGL.GL_UNPACK_ALIGNMENT);
            packRowLength = RawGL.glGetInteger(RawGL.GL_PACK_ROW_LENGTH);
            packAlignment = RawGL.glGetInteger(RawGL.GL_PACK_ALIGNMENT);

            valid = true;
        }

        void restore() {
            if (!valid) {
                return;
            }
            RawGL.glBindFramebuffer(RawGL.GL_READ_FRAMEBUFFER, readFramebuffer);
            if (readBuffer != 0 || readFramebuffer == 0) {
                RawGL.glReadBuffer(readBuffer);
            }
            RawGL.glBindFramebuffer(RawGL.GL_DRAW_FRAMEBUFFER, drawFramebuffer);
            restoreDrawBuffers();
            RawGL.glBindRenderbuffer(RawGL.GL_RENDERBUFFER, renderbuffer);

            RawGL.glUseProgram(program);
            if (RawGL.hasVertexArrays()) {
                RawGL.glBindVertexArray(vertexArray);
            }
            RawGL.glBindBuffer(RawGL.GL_ARRAY_BUFFER, arrayBuffer);
            if (!capturedCoreProfile || vertexArray != 0) {
                RawGL.glBindBuffer(RawGL.GL_ELEMENT_ARRAY_BUFFER, elementArrayBuffer);
            }
            RawGL.glBindBuffer(RawGL.GL_PIXEL_UNPACK_BUFFER, pixelUnpackBuffer);
            RawGL.glBindBuffer(RawGL.GL_PIXEL_PACK_BUFFER, pixelPackBuffer);

            if (uboSlotCount > 0) {
                for (int i = 0; i < uboSlotCount; i++) {
                    int buf = uboBuffers[i];
                    if (buf != 0 && uboSizes[i] > 0L) {
                        RawGL.glBindBufferRange(RawGL.GL_UNIFORM_BUFFER, i, buf, uboStarts[i], uboSizes[i]);
                    } else {
                        RawGL.glBindBufferBase(RawGL.GL_UNIFORM_BUFFER, i, buf);
                    }
                }
                RawGL.glBindBuffer(RawGL.GL_UNIFORM_BUFFER, uniformBuffer);
            }

            boolean samplers = RawGL.hasSamplerObjects();
            for (int unit = 0; unit < unitCount; unit++) {
                RawGL.glActiveTexture(RawGL.GL_TEXTURE0 + unit);
                if (samplers) {
                    RawGL.glBindSampler(unit, boundSamplers[unit]);
                }
                RawGL.glBindTexture(RawGL.GL_TEXTURE_2D, boundTextures[unit]);
                if (!capturedCoreProfile) {
                    setEnabled(RawGL.GL_TEXTURE_2D, texture2dEnabled[unit]);
                }
            }
            RawGL.glActiveTexture(activeTexture);

            setEnabled(RawGL.GL_BLEND, blend);
            RawGL.glBlendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
            RawGL.glBlendEquationSeparate(blendEquationRgb, blendEquationAlpha);
            RawGL.glBlendColor(blendColor[0], blendColor[1], blendColor[2], blendColor[3]);

            setEnabled(RawGL.GL_DEPTH_TEST, depthTest);
            RawGL.glDepthMask(depthMask);
            RawGL.glDepthFunc(depthFunc);
            RawGL.glDepthRange(depthRange[0], depthRange[1]);

            setEnabled(RawGL.GL_CULL_FACE, cull);
            RawGL.glCullFace(cullFaceMode);
            RawGL.glFrontFace(frontFace);

            setEnabled(RawGL.GL_SCISSOR_TEST, scissor);
            RawGL.glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);

            setEnabled(RawGL.GL_STENCIL_TEST, stencilTest);
            RawGL.glStencilMaskSeparate(RawGL.GL_FRONT, stencilWriteMaskFront);
            RawGL.glStencilFuncSeparate(RawGL.GL_FRONT, stencilFuncFront, stencilRefFront, stencilValueMaskFront);
            RawGL.glStencilOpSeparate(RawGL.GL_FRONT, stencilFailFront, stencilPassDepthFailFront, stencilPassDepthPassFront);
            RawGL.glStencilMaskSeparate(RawGL.GL_BACK, stencilWriteMaskBack);
            RawGL.glStencilFuncSeparate(RawGL.GL_BACK, stencilFuncBack, stencilRefBack, stencilValueMaskBack);
            RawGL.glStencilOpSeparate(RawGL.GL_BACK, stencilFailBack, stencilPassDepthFailBack, stencilPassDepthPassBack);

            RawGL.glColorMask(colorMask[0] != 0, colorMask[1] != 0, colorMask[2] != 0, colorMask[3] != 0);
            RawGL.glClearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3]);

            setEnabled(RawGL.GL_POLYGON_OFFSET_FILL, polygonOffsetFill);
            RawGL.glPolygonOffset(polygonOffset[0], polygonOffset[1]);
            int polyMode = polygonMode[0];
            if (polyMode >= 0x1B00 && polyMode <= 0x1B02) {
                RawGL.glPolygonMode(RawGL.GL_FRONT_AND_BACK, polyMode);
            }

            setEnabled(RawGL.GL_COLOR_LOGIC_OP, colorLogicOp);
            RawGL.glLogicOp(logicOpMode);

            setEnabled(RawGL.GL_DITHER, dither);
            setEnabled(RawGL.GL_MULTISAMPLE, multisample);
            setEnabled(RawGL.GL_SAMPLE_ALPHA_TO_COVERAGE, sampleAlphaToCoverage);
            if (RawGL.hasFramebufferSrgb()) {
                setEnabled(RawGL.GL_FRAMEBUFFER_SRGB, framebufferSrgb);
            }
            if (RawGL.hasOpenGL31()) {
                setEnabled(RawGL.GL_PRIMITIVE_RESTART, primitiveRestart);
            }
            if (RawGL.hasOpenGL32()) {
                setEnabled(RawGL.GL_PROGRAM_POINT_SIZE, programPointSize);
            }
            if (RawGL.hasOpenGL30()) {
                setEnabled(RawGL.GL_RASTERIZER_DISCARD, rasterizerDiscard);
            }

            if (!capturedCoreProfile) {
                setEnabled(RawGL.GL_ALPHA_TEST, alphaTest);
                RawGL.glAlphaFunc(alphaFunc, alphaRef);
            }

            RawGL.glPixelStorei(RawGL.GL_UNPACK_ROW_LENGTH, unpackRowLength);
            RawGL.glPixelStorei(RawGL.GL_UNPACK_SKIP_PIXELS, unpackSkipPixels);
            RawGL.glPixelStorei(RawGL.GL_UNPACK_SKIP_ROWS, unpackSkipRows);
            RawGL.glPixelStorei(RawGL.GL_UNPACK_ALIGNMENT, unpackAlignment);
            RawGL.glPixelStorei(RawGL.GL_PACK_ROW_LENGTH, packRowLength);
            RawGL.glPixelStorei(RawGL.GL_PACK_ALIGNMENT, packAlignment);
        }

        private void restoreDrawBuffers() {
            if (drawBufferCount <= 0) {
                return;
            }
            if (drawFramebuffer == 0) {
                RawGL.glDrawBuffer(drawBuffers[0]);
                return;
            }
            boolean multi = false;
            for (int i = 1; i < drawBufferCount; i++) {
                if (drawBuffers[i] != RawGL.GL_NONE) {
                    multi = true;
                    break;
                }
            }
            if (!multi) {
                RawGL.glDrawBuffer(drawBuffers[0]);
            } else {
                int[] slice = drawBufferCount == drawBuffers.length
                        ? drawBuffers
                        : Arrays.copyOf(drawBuffers, drawBufferCount);
                RawGL.glDrawBuffers(slice);
            }
        }

        private static void setEnabled(int cap, boolean enabled) {
            if (enabled) {
                RawGL.glEnable(cap);
            } else {
                RawGL.glDisable(cap);
            }
        }
    }

    private static final GlSnapshot SNAPSHOT = new GlSnapshot();

    private static void restoreMinecraftState() {
        if (!SNAPSHOT.valid) {
            return;
        }
        try {
            SNAPSHOT.restore();
            RawGL.glViewport(SAVED_VIEWPORT[0], SAVED_VIEWPORT[1], SAVED_VIEWPORT[2], SAVED_VIEWPORT[3]);
            SNAPSHOT.valid = false;
        } catch (Throwable t) {
            fail("restoreMinecraftState 失败", t);
        }
    }

    public static int guiWidth() {
        return frameGuiWidth;
    }

    public static int guiHeight() {
        return frameGuiHeight;
    }

    public static double guiScale() {
        return frameGuiScale <= 0 ? 1.0 : frameGuiScale;
    }

    static boolean renderOffscreen(Runnable draw) {
        if (draw == null || inFrame || disabled || context == null) {
            return false;
        }
        savedFbo = RawGL.glGetInteger(RawGL.GL_DRAW_FRAMEBUFFER_BINDING);
        RawGL.glGetIntegerv(RawGL.GL_VIEWPORT, SAVED_VIEWPORT);
        SNAPSHOT.capture(coreProfile, savedFbo);
        try {
            context.resetAll();
            resetPixelUnpackLayout();
            draw.run();
            return true;
        } finally {
            restoreMinecraftState();
        }
    }

    static DirectContext context() {
        return context;
    }

    static boolean isDisabled() {
        return disabled;
    }

    public static void captureTopmostBackdrop() {
        if (!inFrame || disabled || savedFbo < 0) {
            return;
        }
        try {
            Minecraft client = Minecraft.getMinecraft();
            if (client == null || client.currentScreen == null) {
                return;
            }
            GlassBackdrop.captureTopmostNow(savedFbo, client.displayWidth, client.displayHeight);
            if (context != null) {
                context.resetAll();
            }
        } catch (Throwable ignored) {
        }
    }

    public static boolean deferPostCompositeOverlay(Runnable overlay) {
        return false;
    }

    public static Canvas canvas() {
        return canvas;
    }

    public static Image snapshotContent(io.github.humbleui.types.IRect bounds) {
        if (!inFrame || DEBUG_DRAW_DIRECT || disabled || context == null
                || offscreen == null || canvas == null || bounds == null) {
            return null;
        }
        if (bounds.getLeft() < 0 || bounds.getTop() < 0
                || bounds.getRight() > offscreenWidth || bounds.getBottom() > offscreenHeight
                || bounds.getRight() <= bounds.getLeft() || bounds.getBottom() <= bounds.getTop()) {
            return null;
        }
        return offscreen.makeImageSnapshot(bounds);
    }

    public static boolean inFrame() {
        return inFrame;
    }

    public static void shutdown() {
        com.muoniumplayer.core.lyrics3d.WorldLyricsRenderer.releaseResources();
        com.muoniumplayer.core.screens.ncm.PlayerTransitionContentCache.clearAll();
        SkijaTrailRenderer.release();
        GlassLiquidSurface.release();
        GlassRefraction.release();
        GlassBackdrop.invalidate();
        SkijaGfx.dispose();
        SkijaText.dispose();
        SkijaImages.clear();
        closeDirect();
        closeOffscreen();
        if (context != null) {
            context.close();
            context = null;
        }
    }

    private static void closeOffscreen() {
        if (offscreen != null) {
            offscreen.close();
            offscreen = null;
        }
        offscreenWidth = 0;
        offscreenHeight = 0;
        destroyOwnedOffscreenGl();
    }

    private static void closeDirect() {
        if (directSurface != null) {
            directSurface.close();
            directSurface = null;
        }
        if (directTarget != null) {
            directTarget.close();
            directTarget = null;
        }
    }

    private static void maybeResume() {
        long now = System.nanoTime();
        if (now < resumeAtNanos) {
            return;
        }
        if (SkijaCompanionDownload.isRestartRequired()) {
            return;
        }
        resumeAttempts++;
        resumeAtNanos = now + RESUME_INTERVAL_NANOS;
        SkijaNatives.reset();
        disabled = false;
        if (resumeAttempts <= 3 || resumeAttempts % 10 == 0) {
            log("第 " + resumeAttempts + " 次重新评估渲染层（上次原因：" + suspendReason + "）");
        }
    }

    public static boolean isSuspended() {
        return disabled;
    }

    public static String suspendReason() {
        return suspendReason;
    }

    public static int resumeAttempts() {
        return resumeAttempts;
    }

    public static SkijaNatives.Status nativeStatus() {
        return SkijaNatives.status();
    }

    private static void fail(String message, Throwable t) {
        disabled = true;
        resumeAtNanos = System.nanoTime() + RESUME_INTERVAL_NANOS;
        suspendReason = message;
        log("已停用 Skia 渲染层: " + message);
        if (t != null) {
            t.printStackTrace();
        }
    }

    private static void log(String message) {
        System.out.println(TAG + message);
    }
}
