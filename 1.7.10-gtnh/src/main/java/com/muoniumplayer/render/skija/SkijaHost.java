package com.muoniumplayer.render.skija;

import com.muoniumplayer.mixin.MinecraftAccessor;
import io.github.humbleui.skija.BackendRenderTarget;
import io.github.humbleui.skija.Canvas;
import io.github.humbleui.skija.ColorAlphaType;
import io.github.humbleui.skija.ColorSpace;
import io.github.humbleui.skija.ColorType;
import io.github.humbleui.skija.DirectContext;
import io.github.humbleui.skija.FramebufferFormat;
import io.github.humbleui.skija.Image;
import io.github.humbleui.skija.ImageInfo;
import io.github.humbleui.skija.Pixmap;
import io.github.humbleui.skija.Surface;
import io.github.humbleui.skija.SurfaceOrigin;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;
import org.lwjgl.system.MemoryUtil;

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
    /**
     * GTNH 1.7.10 默认采用「HUD 缓存直画 + GuiScreen 缓存离屏」混合策略：
     * <ul>
     *   <li>游戏内 HUD 渲染（{@code currentScreen == null}）：直接复用包装主 FBO 的 Skia Surface
     *       绘制，省去每帧全屏离屏清屏、离屏 flush、makeImageSnapshot 与二次全屏合成；</li>
     *   <li>界面渲染（{@code NCMScreen} / {@code HudStudioScreen} 等）：保留离屏层以 100% 兼容
     *       {@link #snapshotContent} 转场快照与界面内 backdropBlur，同时复用主 FBO 合成 Surface。</li>
     * </ul>
     * 可通过 {@code -Dmuonium.skija.drawDirect=true} 全局强制直画，或
     * {@code -Dmuonium.skija.offscreen=true} / {@code -Dmuonium.skija.drawDirect=false} 全局强制离屏；
     * 若主 FBO 为 MSAA 或包装失败也会自动无缝回退离屏。
     */
    private static final boolean FORCE_DRAW_DIRECT =
            "true".equalsIgnoreCase(System.getProperty("muonium.skija.drawDirect"));
    private static final boolean FORCE_OFFSCREEN = Boolean.getBoolean("muonium.skija.offscreen")
            || "false".equalsIgnoreCase(System.getProperty("muonium.skija.drawDirect"));
    private static final boolean LEGACY_OFFSCREEN = Boolean.getBoolean("muonium.skija.legacyOffscreen");
    private static final boolean FULL_SNAPSHOT = Boolean.getBoolean("muonium.skija.fullSnapshot");
    private static final boolean PROFILE = Boolean.getBoolean("muonium.skija.profile");
    private static final long PROFILE_WINDOW_NANOS = 2_000_000_000L;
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

    // 复用包装主 FBO 的合成目标，避免每帧新建/销毁 native BackendRenderTarget 与 Surface
    private static BackendRenderTarget compositeTarget;
    private static Surface compositeSurface;
    private static int compositeFbo = -1;
    private static int compositeWidth;
    private static int compositeHeight;

    // 可选轻量耗时统计（-Dmuonium.skija.profile=true 时启用，关闭时零开销）
    private static long profWindowStartNs;
    private static int profFrames;
    private static long profCaptureNs;
    private static long profBackdropNs;
    private static long profDrawNs;
    private static long profCompositeNs;
    private static long profRestoreNs;
    private static long profDrawStartNs;
    private static int profWorldFrames;
    private static long profWorldLyricsNs;
    private static boolean frameUsedDirect;

    // ---- Angelica 2.2+ SDL_GPU（Vulkan / D3D12 / Metal）无主 GL 上下文离屏合成状态 ----
    private static final float SDL_RASTER_SCALE = parseSdlScale();
    /** SDL_GPU 模式游戏内 HUD 合成刷新率上限（默认 60 Hz；设为 0 则每帧重绘；打开 GUI 时始终每帧刷新）。 */
    private static final int SDL_HUD_HZ = parseSdlHudHz();
    /** SDL_GPU 模式下优先启用独立隐藏 OpenGL 离屏上下文驱动硬件 GPU Skia（设为 false 则强制 CPU 光栅）。 */
    private static final boolean SDL_GPU_OFFSCREEN =
            !"false".equalsIgnoreCase(System.getProperty("muonium.skija.sdlGpuOffscreen"));
    private static boolean sdlModeChecked;
    private static boolean sdlGpuMode;
    private static boolean sdlModeLogged;
    private static boolean frameUsedSdlGpu;
    private static boolean frameIsSdlHud;
    private static int sdlCompositeTex;
    private static int sdlWidth;
    private static int sdlHeight;
    private static boolean sdlCpuBgra;
    private static ImageInfo sdlSurfaceInfo;
    // 优先路径：独立 1x1 隐藏 SDL OpenGL 上下文 + Skia Ganesh GPU RenderTarget（RTX/独显硬件加速，比 CPU 快 200x）
    private static boolean sdlHiddenGlAttempted;
    private static AngelicaBackendBridge.HiddenSdlGlContext sdlHiddenGl;
    private static DirectContext sdlSkiaContext;
    private static Surface sdlGpuSurface;
    private static Pixmap sdlReadPixmap;
    // 回退路径：高速缓存系统内存 CPU 光栅（当独立 GPU 上下文不可用时无缝回退）
    private static ByteBuffer sdlCpuBuf;
    private static long sdlCpuAddr;
    private static Surface sdlCpuSurface;
    private static Surface sdlActiveSurface;
    private static boolean sdlCachedHudValid;
    private static long sdlLastHudRenderNs;
    private static int sdlCachedGuiW;
    private static int sdlCachedGuiH;
    private static net.minecraft.client.gui.GuiScreen lastSdlBackdropScreen;

    private static float parseSdlScale() {
        String raw = System.getProperty("muonium.skija.sdlScale");
        if (raw == null || raw.isEmpty()) {
            return 1.0f;
        }
        try {
            float v = Float.parseFloat(raw.trim());
            if (Float.isFinite(v)) {
                return Math.max(0.5f, Math.min(1.0f, v));
            }
        } catch (Throwable ignored) {
        }
        return 1.0f;
    }

    private static int parseSdlHudHz() {
        String raw = System.getProperty("muonium.skija.sdlHudHz");
        if (raw == null || raw.isEmpty()) {
            return 60;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return v <= 0 ? 0 : Math.min(240, Math.max(15, v));
        } catch (Throwable ignored) {
            return 60;
        }
    }

    private static long effectiveSdlHudIntervalNs() {
        return SDL_HUD_HZ <= 0 ? 0L : 1_000_000_000L / SDL_HUD_HZ;
    }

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
            if (!sdlModeChecked) {
                sdlModeChecked = true;
                sdlGpuMode = AngelicaBackendBridge.isSdlGpu();
            }
            if (sdlGpuMode) {
                return beginSdlGpuFrame(pixelWidth, pixelHeight, guiWidth, guiHeight);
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

            long t0 = PROFILE ? System.nanoTime() : 0L;
            savedFbo = RawGL.glGetInteger(RawGL.GL_DRAW_FRAMEBUFFER_BINDING);
            RawGL.glGetIntegerv(RawGL.GL_VIEWPORT, SAVED_VIEWPORT);
            // 先拍摄原始驱动状态，再跑 GlassBackdrop（即使 GlassBackdrop 修改状态或抛错也能完整复原）
            SNAPSHOT.capture(coreProfile, savedFbo, FULL_SNAPSHOT);
            long t1 = PROFILE ? System.nanoTime() : 0L;

            float frameTime = partialTickOf(client);
            if (frameTime != lastImmediateBackdropFrameTime) {
                GlassBackdrop.captureNow(savedFbo, pixelWidth, pixelHeight, false);
                lastImmediateBackdropFrameTime = frameTime;
            }
            long t2 = PROFILE ? System.nanoTime() : 0L;

            context.resetAll();
            resetPixelUnpackLayout();

            frameGuiWidth = guiWidth;
            frameGuiHeight = guiHeight;
            frameGuiScale = (double) pixelWidth / (double) guiWidth;

            frameUsedDirect = false;
            boolean wantDirect = !FORCE_OFFSCREEN
                    && (FORCE_DRAW_DIRECT || client.currentScreen == null);
            if (wantDirect) {
                canvas = beginDirect(pixelWidth, pixelHeight);
                if (canvas != null) {
                    frameUsedDirect = true;
                }
            }
            if (canvas == null) {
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
            if (PROFILE) {
                profCaptureNs += (t1 - t0);
                profBackdropNs += (t2 - t1);
                profDrawStartNs = System.nanoTime();
            }
            return canvas;
        } catch (Throwable t) {
            inFrame = false;
            canvas = null;
            try {
                if (!frameUsedDirect) {
                    closeDirect();
                } else {
                    directSurface = null;
                }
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
        Surface s = ensureMainSurface(savedFbo, pixelWidth, pixelHeight, true);
        if (s == null) {
            return null;
        }
        directSurface = s;
        return s.getCanvas();
    }

    public static void invalidateSdlHudCache() {
        sdlCachedHudValid = false;
    }

    /**
     * 在 {@code SDL_GPU} 模式下尝试直接复用显存中已上传的 HUD 纹理（无需每帧清屏/光栅/上传）。
     * 仅在游戏内无 GUI 界面且未到刷新周期时生效，打开 {@code NCMScreen} 等界面时始终逐帧重绘。
     */
    public static boolean tryCompositeCachedSdlHud() {
        if (!sdlGpuMode || disabled || inFrame || !sdlCachedHudValid || sdlCompositeTex <= 0) {
            return false;
        }
        long intervalNs = effectiveSdlHudIntervalNs();
        if (intervalNs <= 0L) {
            return false;
        }
        // 开启真液态玻璃「实时背景采集」时必须逐帧重绘 HUD，避免复用旧 HUD 纹理导致玻璃内画面落后于视角转动
        if (GlassBackdrop.wanted() && GlassBackdrop.realtime()) {
            return false;
        }
        Minecraft client = Minecraft.getMinecraft();
        if (client == null || client.currentScreen != null) {
            sdlCachedHudValid = false;
            return false;
        }
        int pixelWidth = client.displayWidth;
        int pixelHeight = client.displayHeight;
        if (pixelWidth <= 0 || pixelHeight <= 0) {
            return false;
        }
        int rw = Math.max(1, Math.round(pixelWidth * SDL_RASTER_SCALE));
        int rh = Math.max(1, Math.round(pixelHeight * SDL_RASTER_SCALE));
        if (rw != sdlWidth || rh != sdlHeight) {
            sdlCachedHudValid = false;
            return false;
        }
        ScaledResolution sr = new ScaledResolution(client, pixelWidth, pixelHeight);
        int guiWidth = sr.getScaledWidth();
        int guiHeight = sr.getScaledHeight();
        if (guiWidth != sdlCachedGuiW || guiHeight != sdlCachedGuiH) {
            sdlCachedHudValid = false;
            return false;
        }
        long now = System.nanoTime();
        if (now - sdlLastHudRenderNs >= intervalNs) {
            return false;
        }
        long t0 = PROFILE ? now : 0L;
        try {
            AngelicaBackendBridge.compositeHudTexture(sdlCompositeTex, guiWidth, guiHeight);
            if (PROFILE) {
                long t1 = System.nanoTime();
                profCompositeNs += (t1 - t0);
                profFrames++;
                maybeLogProfile(t1);
            }
            return true;
        } catch (Throwable t) {
            sdlCachedHudValid = false;
            return false;
        }
    }

    private static void ensureSdlHiddenGlContext() {
        if (sdlHiddenGlAttempted || !SDL_GPU_OFFSCREEN) {
            return;
        }
        sdlHiddenGlAttempted = true;
        AngelicaBackendBridge.HiddenSdlGlContext gl = AngelicaBackendBridge.createHiddenGlContext();
        if (gl == null) {
            return;
        }
        try {
            DirectContext ctx = DirectContext.makeGL();
            if (ctx == null) {
                gl.close();
                log("SDL_GPU 独立 GPU Skia DirectContext.makeGL() 返回 null，回退 CPU 光栅");
                return;
            }
            sdlHiddenGl = gl;
            sdlSkiaContext = ctx;
            sdlReadPixmap = new Pixmap();
            log("SDL_GPU 独立离屏 GPU Skia 上下文已建立（1x1 隐藏 SDL OpenGL 上下文，全特效 GPU 硬件加速）");
        } catch (Throwable t) {
            gl.close();
            log("SDL_GPU 独立 GPU Skia 初始化失败，回退 CPU 光栅: " + t);
        }
    }

    private static Canvas beginSdlGpuFrame(int pixelWidth, int pixelHeight, int guiWidth, int guiHeight) {
        if (!AngelicaBackendBridge.ensureGlsm()) {
            fail("Angelica SDL_GPU 桥接初始化失败", null);
            return null;
        }
        int rw = Math.max(1, Math.round(pixelWidth * SDL_RASTER_SCALE));
        int rh = Math.max(1, Math.round(pixelHeight * SDL_RASTER_SCALE));
        ensureSdlHiddenGlContext();
        if (!sdlModeLogged) {
            sdlModeLogged = true;
            log("检测到 Angelica SDL_GPU 后端（" + AngelicaBackendBridge.backendName()
                    + "），启用 Skia 合成（mode=" + (sdlSkiaContext != null ? "GPU-Offscreen" : "CPU-CachedRAM")
                    + ", staging=" + AngelicaBackendBridge.supportsTextureStaging()
                    + ", scale=" + SDL_RASTER_SCALE + ", hudHz=" + SDL_HUD_HZ + "）");
        }
        long t0 = PROFILE ? System.nanoTime() : 0L;
        Minecraft clientForBackdrop = Minecraft.getMinecraft();
        net.minecraft.client.gui.GuiScreen openScreen = clientForBackdrop == null ? null : clientForBackdrop.currentScreen;
        float frameTime = partialTickOf(clientForBackdrop);
        if (openScreen == null || frameTime != lastImmediateBackdropFrameTime || openScreen != lastSdlBackdropScreen) {
            SdlGlassBackdrop.captureNow(pixelWidth, pixelHeight, openScreen != null, sdlSkiaContext, sdlHiddenGl);
            lastImmediateBackdropFrameTime = frameTime;
            lastSdlBackdropScreen = openScreen;
        } else {
            SdlGlassBackdrop.pollPendingAsync(sdlSkiaContext, sdlHiddenGl);
        }
        long tBg = PROFILE ? System.nanoTime() : 0L;
        if (PROFILE) {
            profBackdropNs += (tBg - t0);
            t0 = tBg;
        }
        int prevUnit = AngelicaBackendBridge.getActiveTextureUnit();
        int prevTex = AngelicaBackendBridge.getBoundTexture2D();
        try {
            if (prevUnit != 0) {
                AngelicaBackendBridge.activeTexture(RawGL.GL_TEXTURE0);
            }
            long byteSize = (long) rw * (long) rh * 4L;
            long rowBytes = (long) rw * 4L;
            boolean needRebuild = sdlCompositeTex == 0 || sdlWidth != rw || sdlHeight != rh
                    || (sdlSkiaContext != null ? sdlGpuSurface == null : (sdlCpuSurface == null || sdlCpuBuf == null));
            if (needRebuild) {
                closeSdlGpuSurfacesOnly();
                sdlCachedHudValid = false;
                if (sdlCompositeTex == 0) {
                    sdlCompositeTex = AngelicaBackendBridge.genTexture();
                    if (sdlCompositeTex <= 0) {
                        fail("SDL_GPU 合成纹理创建失败", null);
                        return null;
                    }
                }
                AngelicaBackendBridge.bindTexture2D(sdlCompositeTex);
                AngelicaBackendBridge.texParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_MIN_FILTER, RawGL.GL_LINEAR);
                AngelicaBackendBridge.texParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_MAG_FILTER, RawGL.GL_LINEAR);
                AngelicaBackendBridge.texParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_WRAP_S, RawGL.GL_CLAMP_TO_EDGE);
                AngelicaBackendBridge.texParameteri(RawGL.GL_TEXTURE_2D, RawGL.GL_TEXTURE_WRAP_T, RawGL.GL_CLAMP_TO_EDGE);
                AngelicaBackendBridge.texImage2DRgba(rw, rh, null);

                // 探测一次暂存缓冲原生像素序（BGRA vs RGBA），后续 Skia 直接按原生序绘制，上传零换通道
                boolean bgra = false;
                Object probe = AngelicaBackendBridge.beginTextureStaging(0, 0, 0, 1, 1);
                if (probe != null) {
                    bgra = AngelicaBackendBridge.stagingIsBgra(probe);
                    AngelicaBackendBridge.abandonTextureStaging(probe);
                }
                sdlCpuBgra = bgra;
                sdlSurfaceInfo = new ImageInfo(rw, rh,
                        bgra ? ColorType.BGRA_8888 : ColorType.RGBA_8888,
                        ColorAlphaType.PREMUL, ColorSpace.getSRGB());

                if (sdlSkiaContext != null && sdlHiddenGl != null && sdlHiddenGl.makeCurrent()) {
                    try {
                        sdlGpuSurface = Surface.makeRenderTarget(
                                sdlSkiaContext, true, sdlSurfaceInfo, 0, SurfaceOrigin.TOP_LEFT, null);
                    } catch (Throwable t) {
                        log("SDL_GPU 离屏 GPU Surface 建立失败，回退 CPU 光栅: " + t);
                        sdlGpuSurface = null;
                    }
                    if (sdlGpuSurface == null) {
                        closeSdlHiddenGlContext();
                    }
                }
                if (sdlGpuSurface == null) {
                    sdlCpuBuf = MemoryUtil.memAlloc((int) byteSize);
                    sdlCpuAddr = MemoryUtil.memAddress(sdlCpuBuf);
                    sdlCpuSurface = Surface.makeRasterDirect(sdlSurfaceInfo, sdlCpuAddr, rowBytes);
                    if (sdlCpuSurface == null) {
                        closeSdlGpuSurfacesOnly();
                        fail("SDL_GPU Skia 光栅画布创建返回 null", null);
                        return null;
                    }
                }
                sdlWidth = rw;
                sdlHeight = rh;
                log("SDL_GPU 合成目标已建立 " + rw + "x" + rh + " (" + (bgra ? "BGRA8" : "RGBA8")
                        + " " + (sdlGpuSurface != null ? "GPU-RenderTarget" : "CPU-cachedRAM") + ")");
            }

            Surface activeSurf;
            if (sdlGpuSurface != null && sdlHiddenGl != null) {
                sdlHiddenGl.makeCurrent();
                activeSurf = sdlGpuSurface;
                activeSurf.getCanvas().clear(0);
            } else {
                // 回退 CPU 光栅：在高速缓存系统内存中清零并绘制
                MemoryUtil.memSet(sdlCpuAddr, 0, byteSize);
                activeSurf = sdlCpuSurface;
            }

            Minecraft mc = Minecraft.getMinecraft();
            frameIsSdlHud = (mc == null || mc.currentScreen == null);
            if (!frameIsSdlHud) {
                sdlCachedHudValid = false;
            }

            sdlActiveSurface = activeSurf;
            canvas = activeSurf.getCanvas();
            frameGuiWidth = guiWidth;
            frameGuiHeight = guiHeight;
            frameGuiScale = (double) rw / (double) guiWidth;
            frameUsedSdlGpu = true;
            frameUsedDirect = false;

            canvas.save();
            canvas.scale((float) rw / (float) guiWidth, (float) rh / (float) guiHeight);
            inFrame = true;
            SkijaGfx.beginFrame();
            SkijaClip.resetFrame();
            if (PROFILE) {
                long t1 = System.nanoTime();
                profCaptureNs += (t1 - t0);
                profDrawStartNs = t1;
            }
            return canvas;
        } finally {
            AngelicaBackendBridge.bindTexture2D(prevTex);
            if (prevUnit != 0) {
                AngelicaBackendBridge.activeTexture(RawGL.GL_TEXTURE0 + prevUnit);
            }
        }
    }

    private static void endSdlGpuFrame() {
        long tDrawEnd = PROFILE ? System.nanoTime() : 0L;
        long tCompEnd = tDrawEnd;
        try {
            GlassEdgeBatch.abandonIfOpen();
            SkijaGfx.restoreDepthTo(0);
            SkijaGfx.endFrame();
            SkijaClip.resetFrame();
            canvas.restore();

            long byteSize = (long) sdlWidth * (long) sdlHeight * 4L;
            int rowBytes = sdlWidth * 4;
            int prevUnit = AngelicaBackendBridge.getActiveTextureUnit();
            int prevTex = AngelicaBackendBridge.getBoundTexture2D();
            try {
                if (prevUnit != 0) {
                    AngelicaBackendBridge.activeTexture(RawGL.GL_TEXTURE0);
                }
                AngelicaBackendBridge.bindTexture2D(sdlCompositeTex);

                if (sdlGpuSurface != null && sdlSkiaContext != null && sdlHiddenGl != null) {
                    sdlHiddenGl.makeCurrent();
                    sdlSkiaContext.flushAndSubmit(sdlGpuSurface);
                    if (sdlReadPixmap == null) {
                        sdlReadPixmap = new Pixmap();
                    }
                    boolean uploaded = false;
                    Object staging = AngelicaBackendBridge.beginTextureStaging(0, 0, 0, sdlWidth, sdlHeight);
                    if (staging != null) {
                        ByteBuffer dst = AngelicaBackendBridge.stagingBuffer(staging);
                        if (dst != null && dst.remaining() >= byteSize
                                && AngelicaBackendBridge.stagingIsBgra(staging) == sdlCpuBgra) {
                            // GPU 渲染结果直读进 Vulkan 写合并暂存缓冲（零中间 CPU 拷贝）
                            sdlReadPixmap.reset(sdlSurfaceInfo, MemoryUtil.memAddress(dst), rowBytes);
                            boolean ok;
                            try {
                                ok = sdlGpuSurface.readPixels(sdlReadPixmap, 0, 0);
                            } finally {
                                sdlReadPixmap.reset();
                            }
                            if (ok) {
                                uploaded = AngelicaBackendBridge.commitTextureStaging(staging);
                            } else {
                                AngelicaBackendBridge.abandonTextureStaging(staging);
                            }
                        } else {
                            AngelicaBackendBridge.abandonTextureStaging(staging);
                        }
                    }
                    if (!uploaded) {
                        if (sdlCpuBuf == null || sdlCpuBuf.capacity() < byteSize) {
                            if (sdlCpuBuf != null) {
                                MemoryUtil.memFree(sdlCpuBuf);
                            }
                            sdlCpuBuf = MemoryUtil.memAlloc((int) byteSize);
                            sdlCpuAddr = MemoryUtil.memAddress(sdlCpuBuf);
                        }
                        sdlReadPixmap.reset(sdlSurfaceInfo, sdlCpuAddr, rowBytes);
                        boolean ok;
                        try {
                            ok = sdlGpuSurface.readPixels(sdlReadPixmap, 0, 0);
                        } finally {
                            sdlReadPixmap.reset();
                        }
                        if (ok) {
                            sdlCpuBuf.clear();
                            AngelicaBackendBridge.texSubImage2DPixels(0, 0, sdlWidth, sdlHeight, sdlCpuBgra, sdlCpuBuf);
                        }
                    }
                } else {
                    boolean uploaded = false;
                    Object staging = AngelicaBackendBridge.beginTextureStaging(0, 0, 0, sdlWidth, sdlHeight);
                    if (staging != null) {
                        ByteBuffer dst = AngelicaBackendBridge.stagingBuffer(staging);
                        if (dst != null && dst.remaining() >= byteSize
                                && AngelicaBackendBridge.stagingIsBgra(staging) == sdlCpuBgra) {
                            MemoryUtil.memCopy(sdlCpuAddr, MemoryUtil.memAddress(dst), byteSize);
                            uploaded = AngelicaBackendBridge.commitTextureStaging(staging);
                        } else {
                            AngelicaBackendBridge.abandonTextureStaging(staging);
                        }
                    }
                    if (!uploaded && sdlCpuBuf != null) {
                        sdlCpuBuf.clear();
                        AngelicaBackendBridge.texSubImage2DPixels(0, 0, sdlWidth, sdlHeight, sdlCpuBgra, sdlCpuBuf);
                    }
                }
            } finally {
                AngelicaBackendBridge.bindTexture2D(prevTex);
                if (prevUnit != 0) {
                    AngelicaBackendBridge.activeTexture(RawGL.GL_TEXTURE0 + prevUnit);
                }
            }
            AngelicaBackendBridge.compositeHudTexture(sdlCompositeTex, frameGuiWidth, frameGuiHeight);
            if (frameIsSdlHud) {
                sdlCachedHudValid = true;
                sdlLastHudRenderNs = System.nanoTime();
                sdlCachedGuiW = frameGuiWidth;
                sdlCachedGuiH = frameGuiHeight;
            } else {
                sdlCachedHudValid = false;
            }
            if (PROFILE) {
                tCompEnd = System.nanoTime();
            }
        } catch (Throwable t) {
            sdlCachedHudValid = false;
            fail("SDL_GPU endFrame 失败", t);
        } finally {
            canvas = null;
            sdlActiveSurface = null;
            frameUsedSdlGpu = false;
            if (PROFILE) {
                long tRestEnd = System.nanoTime();
                profDrawNs += (tDrawEnd - profDrawStartNs);
                profCompositeNs += (tCompEnd - tDrawEnd);
                profRestoreNs += (tRestEnd - tCompEnd);
                profFrames++;
                maybeLogProfile(tRestEnd);
            }
        }
    }

    private static void closeSdlGpuSurfacesOnly() {
        sdlActiveSurface = null;
        sdlCachedHudValid = false;
        if (sdlGpuSurface != null) {
            if (sdlHiddenGl != null) {
                sdlHiddenGl.makeCurrent();
            }
            sdlGpuSurface.close();
            sdlGpuSurface = null;
        }
        if (sdlCpuSurface != null) {
            sdlCpuSurface.close();
            sdlCpuSurface = null;
        }
        if (sdlCpuBuf != null) {
            MemoryUtil.memFree(sdlCpuBuf);
            sdlCpuBuf = null;
            sdlCpuAddr = 0L;
        }
        sdlSurfaceInfo = null;
    }

    private static void closeSdlHiddenGlContext() {
        if (sdlReadPixmap != null) {
            sdlReadPixmap.close();
            sdlReadPixmap = null;
        }
        if (sdlGpuSurface != null) {
            if (sdlHiddenGl != null) {
                sdlHiddenGl.makeCurrent();
            }
            sdlGpuSurface.close();
            sdlGpuSurface = null;
        }
        if (sdlSkiaContext != null) {
            if (sdlHiddenGl != null) {
                sdlHiddenGl.makeCurrent();
            }
            sdlSkiaContext.close();
            sdlSkiaContext = null;
        }
        if (sdlHiddenGl != null) {
            sdlHiddenGl.close();
            sdlHiddenGl = null;
        }
    }

    private static void closeSdlGpuResources() {
        SdlGlassBackdrop.invalidate();
        closeSdlGpuSurfacesOnly();
        closeSdlHiddenGlContext();
        sdlHiddenGlAttempted = false;
        lastSdlBackdropScreen = null;
        if (sdlCompositeTex > 0) {
            AngelicaBackendBridge.deleteTexture(sdlCompositeTex);
            sdlCompositeTex = 0;
        }
        sdlWidth = 0;
        sdlHeight = 0;
        sdlCachedGuiW = 0;
        sdlCachedGuiH = 0;
        frameUsedSdlGpu = false;
    }

    public static void endFrame() {
        if (!inFrame) {
            return;
        }
        inFrame = false;
        if (frameUsedSdlGpu) {
            endSdlGpuFrame();
            return;
        }
        long tDrawEnd = PROFILE ? System.nanoTime() : 0L;
        long tCompEnd = tDrawEnd;
        try {
            GlassEdgeBatch.abandonIfOpen();
            SkijaGfx.restoreDepthTo(0);
            SkijaGfx.endFrame();
            SkijaClip.resetFrame();
            canvas.restore();
            if (frameUsedDirect) {
                context.flushAndSubmit(directSurface);
            } else {
                composite();
            }
            if (PROFILE) {
                tCompEnd = System.nanoTime();
            }
        } catch (Throwable t) {
            fail("endFrame 失败", t);
        } finally {
            canvas = null;
            long tRestStart = PROFILE ? System.nanoTime() : 0L;
            try {
                if (!frameUsedDirect) {
                    closeDirect();
                } else {
                    directSurface = null;
                }
            } finally {
                restoreMinecraftState();
            }
            if (PROFILE) {
                long tRestEnd = System.nanoTime();
                profDrawNs += (tDrawEnd - profDrawStartNs);
                profCompositeNs += (tCompEnd - tDrawEnd);
                profRestoreNs += (tRestEnd - tRestStart);
                profFrames++;
                maybeLogProfile(tRestEnd);
            }
        }
    }

    private static Surface ensureMainSurface(int fbo, int width, int height, boolean requireNonMsaa) {
        if (compositeSurface != null && compositeFbo == fbo
                && compositeWidth == width && compositeHeight == height) {
            return compositeSurface;
        }
        if (requireNonMsaa) {
            int samples = RawGL.glGetInteger(RawGL.GL_SAMPLES);
            if (samples > 0) {
                return null;
            }
        }
        closeComposite();
        BackendRenderTarget target = BackendRenderTarget.makeGL(
                width, height, 0, 0, fbo, FramebufferFormat.GR_GL_RGBA8);
        Surface surface = Surface.wrapBackendRenderTarget(context, target,
                SurfaceOrigin.BOTTOM_LEFT, ColorType.RGBA_8888, ColorSpace.getSRGB());
        if (surface == null) {
            target.close();
            return null;
        }
        compositeTarget = target;
        compositeSurface = surface;
        compositeFbo = fbo;
        compositeWidth = width;
        compositeHeight = height;
        return surface;
    }

    private static void closeComposite() {
        if (compositeSurface != null) {
            compositeSurface.close();
            compositeSurface = null;
        }
        if (compositeTarget != null) {
            compositeTarget.close();
            compositeTarget = null;
        }
        compositeFbo = -1;
        compositeWidth = 0;
        compositeHeight = 0;
    }

    private static void composite() {
        context.flush(offscreen);
        Surface mcSurface = ensureMainSurface(savedFbo, offscreenWidth, offscreenHeight, false);
        if (mcSurface == null) {
            return;
        }
        try (Image snapshot = offscreen.makeImageSnapshot()) {
            if (snapshot == null) {
                return;
            }
            mcSurface.getCanvas().drawImage(snapshot, 0f, 0f);
            context.flushAndSubmit(mcSurface);
        }
    }

    public static boolean isProfiling() {
        return PROFILE;
    }

    public static void recordWorldLyricsNanos(long elapsedNanos) {
        if (!PROFILE) {
            return;
        }
        profWorldFrames++;
        profWorldLyricsNs += elapsedNanos;
    }

    private static void maybeLogProfile(long nowNs) {
        if (profWindowStartNs == 0L) {
            profWindowStartNs = nowNs;
            return;
        }
        long elapsedNs = nowNs - profWindowStartNs;
        if (elapsedNs < PROFILE_WINDOW_NANOS || profFrames <= 0) {
            return;
        }
        double inv = 1.0 / (profFrames * 1_000_000.0);
        double cap = profCaptureNs * inv;
        double bg = profBackdropNs * inv;
        double drw = profDrawNs * inv;
        double cmp = profCompositeNs * inv;
        double rst = profRestoreNs * inv;
        double tot = cap + bg + drw + cmp + rst;
        double wl = profWorldFrames > 0 ? (profWorldLyricsNs / (profWorldFrames * 1_000_000.0)) : 0.0;
        double wallFps = profFrames / (elapsedNs / 1_000_000_000.0);
        int mcFps = -1;
        try {
            mcFps = MinecraftAccessor.muonium$getDebugFPS();
        } catch (Throwable ignored) {
        }
        log(String.format(java.util.Locale.ROOT,
                "profile (%d frames, mcFps=%d, skijaFps=%.1f, frameMs=%.2f): muonium=%.3fms [snap=%.3f backdrop=%.3f draw=%.3f comp=%.3f restore=%.3f] | worldLyrics=%.3fms (%d) | glassCaptures=%d",
                profFrames, mcFps, wallFps, 1000.0 / Math.max(0.1, wallFps),
                tot, cap, bg, drw, cmp, rst, wl, profWorldFrames, GlassBackdrop.captures()));
        profWindowStartNs = nowNs;
        profFrames = 0;
        profCaptureNs = 0L;
        profBackdropNs = 0L;
        profDrawNs = 0L;
        profCompositeNs = 0L;
        profRestoreNs = 0L;
        profWorldFrames = 0;
        profWorldLyricsNs = 0L;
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
        private static final int HUD_UNITS = 8;
        private static final int MAX_UNITS = 16;
        private static final int MAX_UBO_SLOTS = 8;
        private static final int MAX_DRAW_BUFFERS = 8;

        private boolean limitsQueried;
        private int hudUnitCount = HUD_UNITS;
        private int fullUnitCount = 12;
        private int uboSlotCount;
        private int maxDrawBuffers = 1;

        private boolean valid;
        private boolean capturedCoreProfile;
        private boolean capturedFullMode;
        private int drawFramebuffer;
        private int readFramebuffer;
        private int readBuffer;
        private int renderbuffer;
        private int drawBufferCount;
        private final int[] drawBuffers = new int[MAX_DRAW_BUFFERS];

        private int program;
        private int vertexArray;
        private int arrayBuffer;
        private boolean saveElementArrayBuffer;
        private int elementArrayBuffer;
        private int pixelUnpackBuffer;
        private int pixelPackBuffer;
        private int capturedUboSlots;
        private int uniformBuffer;
        private final int[] uboBuffers = new int[MAX_UBO_SLOTS];
        private final long[] uboStarts = new long[MAX_UBO_SLOTS];
        private final long[] uboSizes = new long[MAX_UBO_SLOTS];

        private int capturedUnitCount;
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
        private boolean saveBlendColor;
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
        private boolean stencilSavedFull;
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
        private boolean savePolygonOffset;
        private final float[] polygonOffset = new float[2];
        private final int[] polygonMode = new int[2];

        private boolean colorLogicOp;
        private boolean saveLogicOp;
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
                    hudUnitCount = Math.min(HUD_UNITS, maxUnits);
                    fullUnitCount = Math.min(MAX_UNITS, maxUnits);
                }
            } catch (Throwable ignored) {
                hudUnitCount = HUD_UNITS;
                fullUnitCount = 12;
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

        private static boolean isConstantBlendFactor(int factor) {
            return factor == RawGL.GL_CONSTANT_COLOR
                    || factor == RawGL.GL_ONE_MINUS_CONSTANT_COLOR
                    || factor == RawGL.GL_CONSTANT_ALPHA
                    || factor == RawGL.GL_ONE_MINUS_CONSTANT_ALPHA;
        }

        void capture(boolean isCore, int currentDrawFbo, boolean fullMode) {
            valid = false;
            capturedCoreProfile = isCore;
            capturedFullMode = fullMode;
            queryLimitsOnce();

            drawFramebuffer = currentDrawFbo;
            readFramebuffer = RawGL.glGetInteger(RawGL.GL_READ_FRAMEBUFFER_BINDING);
            if (fullMode) {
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
            } else {
                // HUD / Screen 阶段目标恒为单颜色附件 FBO，避免每帧同步查询 8 路 MRT 与 renderbuffer
                drawBufferCount = 1;
                drawBuffers[0] = RawGL.glGetInteger(
                        currentDrawFbo == 0 ? RawGL.GL_DRAW_BUFFER : RawGL.GL_DRAW_BUFFER0);
            }

            program = RawGL.glGetInteger(RawGL.GL_CURRENT_PROGRAM);
            vertexArray = RawGL.hasVertexArrays() ? RawGL.glGetInteger(RawGL.GL_VERTEX_ARRAY_BINDING) : 0;
            arrayBuffer = RawGL.glGetInteger(RawGL.GL_ARRAY_BUFFER_BINDING);
            // Core Profile 下 EBO 绑定属于 VAO 自身状态，恢复 VAO 时驱动自动复原；仅 Compat VAO=0 或完整模式需显式保存
            saveElementArrayBuffer = fullMode || (!isCore && vertexArray == 0);
            if (saveElementArrayBuffer) {
                elementArrayBuffer = RawGL.glGetInteger(RawGL.GL_ELEMENT_ARRAY_BUFFER_BINDING);
            }
            pixelUnpackBuffer = RawGL.glGetInteger(RawGL.GL_PIXEL_UNPACK_BUFFER_BINDING);
            if (fullMode) {
                pixelPackBuffer = RawGL.glGetInteger(RawGL.GL_PIXEL_PACK_BUFFER_BINDING);
            }

            // Angelica FFPUniformBlock 仅占用 UBO 槽 0；HUD 阶段只需保槽 0，省去 7 组 indexed glGetInteger64i
            capturedUboSlots = uboSlotCount == 0 ? 0 : (fullMode ? uboSlotCount : 1);
            if (capturedUboSlots > 0) {
                uniformBuffer = RawGL.glGetInteger(RawGL.GL_UNIFORM_BUFFER_BINDING);
                for (int i = 0; i < capturedUboSlots; i++) {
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
            capturedUnitCount = fullMode ? fullUnitCount : hudUnitCount;
            for (int unit = 0; unit < capturedUnitCount; unit++) {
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
            saveBlendColor = fullMode
                    || isConstantBlendFactor(blendSrcRgb) || isConstantBlendFactor(blendDstRgb)
                    || isConstantBlendFactor(blendSrcAlpha) || isConstantBlendFactor(blendDstAlpha);
            if (saveBlendColor) {
                RawGL.glGetFloatv(RawGL.GL_BLEND_COLOR, blendColor);
            }

            depthTest = RawGL.glIsEnabled(RawGL.GL_DEPTH_TEST);
            depthMask = RawGL.glGetInteger(RawGL.GL_DEPTH_WRITEMASK) != 0;
            depthFunc = RawGL.glGetInteger(RawGL.GL_DEPTH_FUNC);
            RawGL.glGetFloatv(RawGL.GL_DEPTH_RANGE, depthRange);

            cull = RawGL.glIsEnabled(RawGL.GL_CULL_FACE);
            cullFaceMode = RawGL.glGetInteger(RawGL.GL_CULL_FACE_MODE);
            frontFace = RawGL.glGetInteger(RawGL.GL_FRONT_FACE);

            scissor = RawGL.glIsEnabled(RawGL.GL_SCISSOR_TEST);
            RawGL.glGetIntegerv(RawGL.GL_SCISSOR_BOX, scissorBox);

            // 未开启模板测试时跳过 14 次正反双面模板查询，还原时直接复位至 GL 默认值
            stencilTest = RawGL.glIsEnabled(RawGL.GL_STENCIL_TEST);
            stencilSavedFull = stencilTest || fullMode;
            if (stencilSavedFull) {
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
            }

            RawGL.glGetIntegerv(RawGL.GL_COLOR_WRITEMASK, colorMask);
            RawGL.glGetFloatv(RawGL.GL_COLOR_CLEAR_VALUE, clearColor);

            polygonOffsetFill = RawGL.glIsEnabled(RawGL.GL_POLYGON_OFFSET_FILL);
            savePolygonOffset = polygonOffsetFill || fullMode;
            if (savePolygonOffset) {
                polygonOffset[0] = RawGL.glGetFloat(RawGL.GL_POLYGON_OFFSET_FACTOR);
                polygonOffset[1] = RawGL.glGetFloat(RawGL.GL_POLYGON_OFFSET_UNITS);
            }
            if (fullMode) {
                polygonMode[0] = RawGL.GL_FILL;
                polygonMode[1] = RawGL.GL_FILL;
                RawGL.glGetIntegerv(RawGL.GL_POLYGON_MODE, polygonMode);
            }

            colorLogicOp = RawGL.glIsEnabled(RawGL.GL_COLOR_LOGIC_OP);
            saveLogicOp = colorLogicOp || fullMode;
            if (saveLogicOp) {
                logicOpMode = RawGL.glGetInteger(RawGL.GL_LOGIC_OP_MODE);
            }

            dither = RawGL.glIsEnabled(RawGL.GL_DITHER);
            multisample = RawGL.glIsEnabled(RawGL.GL_MULTISAMPLE);
            framebufferSrgb = RawGL.hasFramebufferSrgb() && RawGL.glIsEnabled(RawGL.GL_FRAMEBUFFER_SRGB);
            primitiveRestart = RawGL.hasOpenGL31() && RawGL.glIsEnabled(RawGL.GL_PRIMITIVE_RESTART);
            if (fullMode) {
                sampleAlphaToCoverage = RawGL.glIsEnabled(RawGL.GL_SAMPLE_ALPHA_TO_COVERAGE);
                programPointSize = RawGL.hasOpenGL32() && RawGL.glIsEnabled(RawGL.GL_PROGRAM_POINT_SIZE);
                rasterizerDiscard = RawGL.hasOpenGL30() && RawGL.glIsEnabled(RawGL.GL_RASTERIZER_DISCARD);
            }

            if (!isCore) {
                alphaTest = RawGL.glIsEnabled(RawGL.GL_ALPHA_TEST);
                alphaFunc = RawGL.glGetInteger(RawGL.GL_ALPHA_TEST_FUNC);
                alphaRef = RawGL.glGetFloat(RawGL.GL_ALPHA_TEST_REF);
            }

            unpackRowLength = RawGL.glGetInteger(RawGL.GL_UNPACK_ROW_LENGTH);
            unpackSkipPixels = RawGL.glGetInteger(RawGL.GL_UNPACK_SKIP_PIXELS);
            unpackSkipRows = RawGL.glGetInteger(RawGL.GL_UNPACK_SKIP_ROWS);
            unpackAlignment = RawGL.glGetInteger(RawGL.GL_UNPACK_ALIGNMENT);
            if (fullMode) {
                packRowLength = RawGL.glGetInteger(RawGL.GL_PACK_ROW_LENGTH);
                packAlignment = RawGL.glGetInteger(RawGL.GL_PACK_ALIGNMENT);
            }

            valid = true;
        }

        void restore() {
            if (!valid) {
                return;
            }
            RawGL.glBindFramebuffer(RawGL.GL_READ_FRAMEBUFFER, readFramebuffer);
            if (capturedFullMode && (readBuffer != 0 || readFramebuffer == 0)) {
                RawGL.glReadBuffer(readBuffer);
            }
            RawGL.glBindFramebuffer(RawGL.GL_DRAW_FRAMEBUFFER, drawFramebuffer);
            restoreDrawBuffers();
            if (capturedFullMode) {
                RawGL.glBindRenderbuffer(RawGL.GL_RENDERBUFFER, renderbuffer);
            }

            RawGL.glUseProgram(program);
            if (RawGL.hasVertexArrays()) {
                RawGL.glBindVertexArray(vertexArray);
            }
            RawGL.glBindBuffer(RawGL.GL_ARRAY_BUFFER, arrayBuffer);
            if (saveElementArrayBuffer && (!capturedCoreProfile || vertexArray != 0)) {
                RawGL.glBindBuffer(RawGL.GL_ELEMENT_ARRAY_BUFFER, elementArrayBuffer);
            }
            RawGL.glBindBuffer(RawGL.GL_PIXEL_UNPACK_BUFFER, pixelUnpackBuffer);
            if (capturedFullMode) {
                RawGL.glBindBuffer(RawGL.GL_PIXEL_PACK_BUFFER, pixelPackBuffer);
            }

            if (capturedUboSlots > 0) {
                for (int i = 0; i < capturedUboSlots; i++) {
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
            for (int unit = 0; unit < capturedUnitCount; unit++) {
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
            if (saveBlendColor) {
                RawGL.glBlendColor(blendColor[0], blendColor[1], blendColor[2], blendColor[3]);
            }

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
            if (stencilSavedFull) {
                RawGL.glStencilMaskSeparate(RawGL.GL_FRONT, stencilWriteMaskFront);
                RawGL.glStencilFuncSeparate(RawGL.GL_FRONT, stencilFuncFront, stencilRefFront, stencilValueMaskFront);
                RawGL.glStencilOpSeparate(RawGL.GL_FRONT, stencilFailFront, stencilPassDepthFailFront, stencilPassDepthPassFront);
                RawGL.glStencilMaskSeparate(RawGL.GL_BACK, stencilWriteMaskBack);
                RawGL.glStencilFuncSeparate(RawGL.GL_BACK, stencilFuncBack, stencilRefBack, stencilValueMaskBack);
                RawGL.glStencilOpSeparate(RawGL.GL_BACK, stencilFailBack, stencilPassDepthFailBack, stencilPassDepthPassBack);
            } else {
                RawGL.glStencilMaskSeparate(RawGL.GL_FRONT_AND_BACK, 0xFF);
                RawGL.glStencilFuncSeparate(RawGL.GL_FRONT_AND_BACK, RawGL.GL_ALWAYS, 0, 0xFF);
                RawGL.glStencilOpSeparate(RawGL.GL_FRONT_AND_BACK, RawGL.GL_KEEP, RawGL.GL_KEEP, RawGL.GL_KEEP);
            }

            RawGL.glColorMask(colorMask[0] != 0, colorMask[1] != 0, colorMask[2] != 0, colorMask[3] != 0);
            RawGL.glClearColor(clearColor[0], clearColor[1], clearColor[2], clearColor[3]);

            setEnabled(RawGL.GL_POLYGON_OFFSET_FILL, polygonOffsetFill);
            if (savePolygonOffset) {
                RawGL.glPolygonOffset(polygonOffset[0], polygonOffset[1]);
            }
            if (capturedFullMode) {
                int polyMode = polygonMode[0];
                if (polyMode >= 0x1B00 && polyMode <= 0x1B02) {
                    RawGL.glPolygonMode(RawGL.GL_FRONT_AND_BACK, polyMode);
                }
            }

            setEnabled(RawGL.GL_COLOR_LOGIC_OP, colorLogicOp);
            if (saveLogicOp) {
                RawGL.glLogicOp(logicOpMode);
            }

            setEnabled(RawGL.GL_DITHER, dither);
            setEnabled(RawGL.GL_MULTISAMPLE, multisample);
            if (RawGL.hasFramebufferSrgb()) {
                setEnabled(RawGL.GL_FRAMEBUFFER_SRGB, framebufferSrgb);
            }
            if (RawGL.hasOpenGL31()) {
                setEnabled(RawGL.GL_PRIMITIVE_RESTART, primitiveRestart);
            }
            if (capturedFullMode) {
                setEnabled(RawGL.GL_SAMPLE_ALPHA_TO_COVERAGE, sampleAlphaToCoverage);
                if (RawGL.hasOpenGL32()) {
                    setEnabled(RawGL.GL_PROGRAM_POINT_SIZE, programPointSize);
                }
                if (RawGL.hasOpenGL30()) {
                    setEnabled(RawGL.GL_RASTERIZER_DISCARD, rasterizerDiscard);
                }
            }

            if (!capturedCoreProfile) {
                setEnabled(RawGL.GL_ALPHA_TEST, alphaTest);
                RawGL.glAlphaFunc(alphaFunc, alphaRef);
            }

            RawGL.glPixelStorei(RawGL.GL_UNPACK_ROW_LENGTH, unpackRowLength);
            RawGL.glPixelStorei(RawGL.GL_UNPACK_SKIP_PIXELS, unpackSkipPixels);
            RawGL.glPixelStorei(RawGL.GL_UNPACK_SKIP_ROWS, unpackSkipRows);
            RawGL.glPixelStorei(RawGL.GL_UNPACK_ALIGNMENT, unpackAlignment);
            if (capturedFullMode) {
                RawGL.glPixelStorei(RawGL.GL_PACK_ROW_LENGTH, packRowLength);
                RawGL.glPixelStorei(RawGL.GL_PACK_ALIGNMENT, packAlignment);
            }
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
        // 3D 世界阶段可能处于 Iris 光影 MRT 帧缓冲，使用完整快照保护全部 MRT 与 UBO 槽
        SNAPSHOT.capture(coreProfile, savedFbo, true);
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
        if (!inFrame || disabled) {
            return;
        }
        try {
            Minecraft client = Minecraft.getMinecraft();
            if (client == null || client.currentScreen == null) {
                return;
            }
            if (sdlGpuMode) {
                SdlGlassBackdrop.captureTopmostNow(
                        client.displayWidth, client.displayHeight, sdlSkiaContext, sdlHiddenGl);
                return;
            }
            if (savedFbo < 0) {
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
        if (!inFrame || disabled || canvas == null || bounds == null) {
            return null;
        }
        if (frameUsedSdlGpu) {
            if (sdlActiveSurface == null
                    || bounds.getLeft() < 0 || bounds.getTop() < 0
                    || bounds.getRight() > sdlWidth || bounds.getBottom() > sdlHeight
                    || bounds.getRight() <= bounds.getLeft() || bounds.getBottom() <= bounds.getTop()) {
                return null;
            }
            return sdlActiveSurface.makeImageSnapshot(bounds);
        }
        if (frameUsedDirect || context == null || offscreen == null) {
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
        if (!sdlGpuMode) {
            GlassBackdrop.invalidate();
        }
        SkijaGfx.dispose();
        SkijaText.dispose();
        SkijaImages.clear();
        AngelicaBackendBridge.clearRasterImages();
        closeSdlGpuResources();
        closeDirect();
        closeComposite();
        closeOffscreen();
        if (context != null) {
            context.close();
            context = null;
        }
    }

    private static void closeOffscreen() {
        closeComposite();
        if (offscreen != null) {
            offscreen.close();
            offscreen = null;
        }
        offscreenWidth = 0;
        offscreenHeight = 0;
        destroyOwnedOffscreenGl();
    }

    private static void closeDirect() {
        // directSurface 复用了 ensureMainSurface 缓存的 compositeSurface，由 closeComposite() 统一释放，绝不重复 close
        directSurface = null;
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
        closeSdlGpuResources();
        closeComposite();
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
