package com.muoniumplayer.render.skija;

import io.github.humbleui.skija.Canvas;
import io.github.humbleui.skija.ColorAlphaType;
import io.github.humbleui.skija.ColorSpace;
import io.github.humbleui.skija.ColorType;
import io.github.humbleui.skija.Data;
import io.github.humbleui.skija.DirectContext;
import io.github.humbleui.skija.FilterTileMode;
import io.github.humbleui.skija.Image;
import io.github.humbleui.skija.ImageFilter;
import io.github.humbleui.skija.ImageInfo;
import io.github.humbleui.skija.Paint;
import io.github.humbleui.skija.Pixmap;
import io.github.humbleui.skija.RuntimeEffect;
import io.github.humbleui.skija.Shader;
import io.github.humbleui.skija.Surface;
import io.github.humbleui.skija.SurfaceOrigin;
import io.github.humbleui.types.Rect;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Angelica 2.2+ {@code SDL_GPU / Vulkan} 模式下的真液态玻璃实时背景采集与 GPU 预模糊缓存。
 *
 * <p>在 OpenGL 模式下完全不启用（由上游 {@link GlassBackdrop} 原路径运行，零回退）；
 * 在 {@code SDL_GPU / Vulkan} 模式下由 {@code addon.gradle} ASM 挂钩将 {@link GlassBackdrop}
 * 的读取与生命周期方法转发至本类：
 * <ol>
 *   <li>通过 {@link AngelicaBackendBridge#captureDownscaledBackdrop} 在 Vulkan GPU 上将主画面
 *       双线性降采样 blit 至低分辨率小 FBO（按 {@code HudConfig.glassBackdropScale}），再读回并
 *       翻转强制不透明；</li>
 *   <li>将降采样像素上传至独立隐藏 GPU 离屏 Skia（{@code sdlSkiaContext}）的可复用
 *       {@link Surface}，并按与上游一致的半 sigma 分档做 GPU 高斯预模糊与可选亮部 bloom 缓存；</li>
 *   <li>默认按 30 Hz 采集（{@code -Dmuonium.glass.sdlHz} 可调，切换世界↔界面时立即刷新），
 *       让 {@link GlassLiquidSurface}、{@link SkijaEffects#frostedBackdrop} 与 {@link GlassEdgeBatch}
 *       在 Vulkan 下呈现与 OpenGL 一致的真液态玻璃折射与毛玻璃效果，同时保持高帧率。</li>
 * </ol>
 * </p>
 */
public final class SdlGlassBackdrop {

    private static final String TAG = "[MuoniumPlayer/SdlGlassBackdrop] ";
    private static final int DEFAULT_HZ = parseHz();
    /** 仅在显式开启 -Dmuonium.glass.sdlAsync=true 时，实时模式下才改用 1 帧异步环（换更高 FPS）。 */
    private static final boolean FORCE_ASYNC_IN_REALTIME = Boolean.getBoolean("muonium.glass.sdlAsync");
    private static final long STALE_BORROW_CAPTURES = 8L;
    private static final float BLOOM_SIGMA_FACTOR = 1.6f;
    private static final float BLOOM_SIGMA_FLOOR = 6f;

    private static final class BlurSlot {
        Surface surface;
        Image image;
        int width;
        int height;

        void closeImage() {
            if (image != null) {
                image.close();
                image = null;
            }
        }

        void closeAll() {
            closeImage();
            if (surface != null) {
                surface.close();
                surface = null;
            }
            width = 0;
            height = 0;
        }
    }

    private static final class Target {
        final int[] fboState = new int[4];
        final AngelicaBackendBridge.AsyncBackdropRing asyncRing = new AngelicaBackendBridge.AsyncBackdropRing();
        int width;
        int height;
        boolean surfaceBgra;
        Surface rawSurface;
        Image rawImage;
        long captures;
        final BlurSlot[] blurSlots = new BlurSlot[GlassBlurLevels.SLOTS];
        final GlassBlurLevels blurLevels = new GlassBlurLevels();
        final BlurSlot bloomSlot = new BlurSlot();
        long bloomBuiltAtCapture = -1L;
        Shader bloomChild;
        Image bloomChildImage;

        Target() {
            for (int i = 0; i < blurSlots.length; i++) {
                blurSlots[i] = new BlurSlot();
            }
        }

        void closeDerivedImages() {
            for (BlurSlot s : blurSlots) {
                s.closeImage();
            }
            bloomSlot.closeImage();
            if (bloomChild != null) {
                bloomChild.close();
                bloomChild = null;
            }
            bloomChildImage = null;
            bloomBuiltAtCapture = -1L;
        }

        void closeSkiaResources() {
            closeDerivedImages();
            if (rawImage != null) {
                rawImage.close();
                rawImage = null;
            }
            if (rawSurface != null) {
                rawSurface.close();
                rawSurface = null;
            }
            for (BlurSlot s : blurSlots) {
                s.closeAll();
            }
            bloomSlot.closeAll();
            blurLevels.reset();
            width = 0;
            height = 0;
        }
    }

    private static final Target baseTarget = new Target();
    private static final Target topmostTarget = new Target();

    private static boolean topmostRequested;
    private static boolean topmostAvailable;
    private static boolean broken;
    private static boolean blurBroken;
    private static boolean bloomBroken;
    private static boolean loggedFirstCapture;

    private static long totalCaptures;
    private static long lastCaptureStartNs;
    private static long lastCaptureDurationNs;
    private static boolean lastCaptureIncludedScreen;

    private static DirectContext boundContext;
    private static AngelicaBackendBridge.HiddenSdlGlContext boundHiddenGl;
    private static ByteBuffer scratchBottomUp;
    private static ByteBuffer scratchTopDown;
    private static final int[] ASYNC_POLL_OUT = new int[3];
    private static Pixmap uploadPixmap;

    private static RuntimeEffect bloomEffect;
    private static boolean bloomEffectUnavailable;

    private SdlGlassBackdrop() {
    }

    private static int parseHz() {
        String raw = System.getProperty("muonium.glass.sdlHz");
        if (raw == null || raw.isEmpty()) {
            return 30;
        }
        try {
            int hz = Integer.parseInt(raw.trim());
            return Math.max(5, Math.min(60, hz));
        } catch (Throwable ignored) {
            return 30;
        }
    }

    private static int downscale() {
        if (GlassBackdrop.DEBUG_PROBE) {
            return Math.max(1, Integer.getInteger("muonium.glass.downscale", 1));
        }
        return Math.max(1, Math.min(4, com.muoniumplayer.core.settings.HudConfig.glassBackdropScale));
    }

    private static Target activeTarget() {
        return topmostRequested && topmostTarget.rawImage != null ? topmostTarget : baseTarget;
    }

    /** 采集主画面到 baseTarget（在 Skia 开始绘制前、主画面干净时调用）。 */
    static void captureNow(int srcWidth, int srcHeight, boolean screenVisible,
                           DirectContext skiaContext, AngelicaBackendBridge.HiddenSdlGlContext hiddenGl) {
        captureInto(srcWidth, srcHeight, screenVisible, false, skiaContext, hiddenGl);
    }

    /** 采集已完成的原版 GuiScreen 到 topmostTarget（供悬浮在界面上的灵动岛采样）。 */
    static void captureTopmostNow(int srcWidth, int srcHeight,
                                  DirectContext skiaContext, AngelicaBackendBridge.HiddenSdlGlContext hiddenGl) {
        captureInto(srcWidth, srcHeight, true, true, skiaContext, hiddenGl);
    }

    /** 每帧开头非阻塞收割任意已完成的异步 Vulkan 下载（仅非实时节能模式生效，耗时 ~1us）。 */
    static void pollPendingAsync(DirectContext skiaContext, AngelicaBackendBridge.HiddenSdlGlContext hiddenGl) {
        if (broken || SkijaHost.isDisabled() || !baseTarget.asyncRing.hasPending()) {
            return;
        }
        if (GlassBackdrop.realtime() && !FORCE_ASYNC_IN_REALTIME) {
            return;
        }
        if (boundContext != skiaContext) {
            releaseSkiaSideOnly();
            boundContext = skiaContext;
        }
        boundHiddenGl = hiddenGl;
        harvestAsyncIfReady(baseTarget);
    }

    private static boolean harvestAsyncIfReady(Target dst) {
        if (!dst.asyncRing.hasPending() || scratchTopDown == null) {
            return false;
        }
        long t0 = System.nanoTime();
        if (!AngelicaBackendBridge.pollAsyncBackdrop(dst.asyncRing, scratchTopDown, ASYNC_POLL_OUT)) {
            return false;
        }
        int w = ASYNC_POLL_OUT[0];
        int h = ASYNC_POLL_OUT[1];
        boolean bgra = ASYNC_POLL_OUT[2] != 0;
        if (!uploadToSkia(dst, w, h, bgra, scratchTopDown)) {
            return false;
        }
        dst.captures++;
        totalCaptures++;
        lastCaptureDurationNs = System.nanoTime() - t0;
        return true;
    }

    private static void captureInto(int srcWidth, int srcHeight, boolean screenVisible, boolean topmost,
                                    DirectContext skiaContext, AngelicaBackendBridge.HiddenSdlGlContext hiddenGl) {
        if (!topmost) {
            topmostAvailable = false;
        }
        if (broken || SkijaHost.isDisabled() || !GlassBackdrop.wanted()) {
            return;
        }
        if (srcWidth <= 0 || srcHeight <= 0 || !AngelicaBackendBridge.supportsBackdropBlit()) {
            return;
        }

        // 上下文切换时先清理旧 GPU 资源
        if (boundContext != skiaContext) {
            releaseSkiaSideOnly();
            boundContext = skiaContext;
            boundHiddenGl = hiddenGl;
        } else {
            boundHiddenGl = hiddenGl;
        }

        int down = downscale();
        int dstW = Math.max(1, srcWidth / down);
        int dstH = Math.max(1, srcHeight / down);
        int byteSize = dstW * dstH * 4;
        ensureScratch(byteSize);

        Target dst = topmost ? topmostTarget : baseTarget;
        boolean realtime = GlassBackdrop.realtime();
        boolean useAsync = !topmost && totalCaptures > 0
                && (!realtime || FORCE_ASYNC_IN_REALTIME)
                && AngelicaBackendBridge.supportsAsyncBackdropDownload();

        if (!topmost && dst.asyncRing.hasPending()) {
            if (useAsync) {
                harvestAsyncIfReady(dst);
            } else {
                // 运行中切换回 0 帧同步模式时，立即释放旧异步槽，避免历史帧污染同步画面
                AngelicaBackendBridge.deleteAsyncBackdropRing(dst.asyncRing);
            }
        }

        long now = System.nanoTime();
        boolean sceneChanged = !topmost && totalCaptures > 0 && screenVisible != lastCaptureIncludedScreen;
        if (!topmost && totalCaptures > 0 && !realtime && !sceneChanged) {
            int effectiveHz = screenVisible ? DEFAULT_HZ : Math.min(DEFAULT_HZ, 30);
            long intervalNs = 1_000_000_000L / Math.max(1, effectiveHz);
            if ((now - lastCaptureStartNs) < intervalNs) {
                return;
            }
        }
        if (!topmost) {
            lastCaptureStartNs = now;
        }

        // 实时模式（HudConfig.glassRealtimeCapture=true）：同步采集本帧画面（0 帧延迟，玻璃内外完全同步无拖影）；
        // 非实时节能模式（glassRealtimeCapture=false）：走双槽零停顿异步下载环（~0.065ms/帧，高帧率）。
        // 切换世界↔界面（sceneChanged）始终同步抓 1 帧，杜绝切屏瞬间残留旧画面。
        if (useAsync && !sceneChanged) {
            if (AngelicaBackendBridge.enqueueAsyncBackdrop(dst.asyncRing, dst.fboState, srcWidth, srcHeight, dstW, dstH)) {
                lastCaptureIncludedScreen = screenVisible;
                return;
            }
        }

        if (!AngelicaBackendBridge.captureDownscaledBackdrop(
                dst.fboState, srcWidth, srcHeight, dstW, dstH, scratchBottomUp, scratchTopDown)) {
            broken = true;
            System.out.println(TAG + "Vulkan 背景 blit/readPixels 失败，液态玻璃自动退回无背景模式");
            return;
        }

        if (!uploadToSkia(dst, dstW, dstH, false, scratchTopDown)) {
            return;
        }

        dst.captures++;
        totalCaptures++;
        lastCaptureDurationNs = System.nanoTime() - now;
        if (topmost) {
            topmostAvailable = true;
        } else {
            lastCaptureIncludedScreen = screenVisible;
        }
        if (!loggedFirstCapture) {
            loggedFirstCapture = true;
            System.out.println(TAG + "SDL_GPU/Vulkan 真液态玻璃背景首次采集成功 "
                    + srcWidth + "x" + srcHeight + " -> " + dstW + "x" + dstH
                    + " (down=" + down + ", " + (boundContext != null ? "GPU-Skia" : "CPU-Skia")
                    + ", mode=" + (realtime && !FORCE_ASYNC_IN_REALTIME ? "0-frame-sync" : "async-ring")
                    + ", " + (lastCaptureDurationNs / 1000L) + "us)");
        }
    }

    private static void ensureScratch(int byteSize) {
        if (scratchBottomUp == null || scratchBottomUp.capacity() < byteSize) {
            if (scratchBottomUp != null) {
                MemoryUtil.memFree(scratchBottomUp);
            }
            scratchBottomUp = MemoryUtil.memAlloc(byteSize);
        }
        if (scratchTopDown == null || scratchTopDown.capacity() < byteSize) {
            if (scratchTopDown != null) {
                MemoryUtil.memFree(scratchTopDown);
            }
            scratchTopDown = MemoryUtil.memAlloc(byteSize);
        }
    }

    private static boolean uploadToSkia(Target dst, int w, int h, boolean bgra, ByteBuffer topDownPixels) {
        ImageInfo info = new ImageInfo(w, h,
                bgra ? ColorType.BGRA_8888 : ColorType.RGBA_8888,
                ColorAlphaType.PREMUL, ColorSpace.getSRGB());
        int rowBytes = w * 4;
        try {
            if (boundContext != null && boundHiddenGl != null && boundHiddenGl.makeCurrent()) {
                if (dst.rawSurface == null || dst.width != w || dst.height != h || dst.surfaceBgra != bgra) {
                    dst.closeSkiaResources();
                    dst.rawSurface = Surface.makeRenderTarget(boundContext, true, info, 0, SurfaceOrigin.TOP_LEFT, null);
                    if (dst.rawSurface == null) {
                        return false;
                    }
                    dst.width = w;
                    dst.height = h;
                    dst.surfaceBgra = bgra;
                }
                if (dst.rawImage != null) {
                    dst.rawImage.close();
                    dst.rawImage = null;
                }
                if (uploadPixmap == null) {
                    uploadPixmap = new Pixmap();
                }
                uploadPixmap.reset(info, MemoryUtil.memAddress(topDownPixels), rowBytes);
                try {
                    dst.rawSurface.writePixels(uploadPixmap, 0, 0);
                } finally {
                    uploadPixmap.reset();
                }
                dst.rawImage = dst.rawSurface.makeImageSnapshot();
                return dst.rawImage != null;
            }
            // CPU 光栅回退：直接用拷贝字节创建不可变光栅 Image
            if (dst.width != w || dst.height != h || dst.surfaceBgra != bgra) {
                dst.closeSkiaResources();
                dst.width = w;
                dst.height = h;
                dst.surfaceBgra = bgra;
            }
            if (dst.rawImage != null) {
                dst.rawImage.close();
                dst.rawImage = null;
            }
            byte[] copy = new byte[w * h * 4];
            topDownPixels.clear();
            topDownPixels.get(copy);
            dst.rawImage = Image.makeRasterFromBytes(info, copy, rowBytes);
            return dst.rawImage != null;
        } catch (Throwable t) {
            System.err.println(TAG + "上传液态玻璃背景至 Skia 失败: " + t);
            return false;
        }
    }

    // ==================== ASM 转发入口（由 addon.gradle 挂钩 GlassBackdrop 调用） ====================

    public static Image image() {
        if (broken) {
            return null;
        }
        return activeTarget().rawImage;
    }

    public static boolean pushTopmost() {
        boolean prev = topmostRequested;
        topmostRequested = topmostAvailable && topmostTarget.rawImage != null;
        return prev;
    }

    public static void popTopmost(boolean previous) {
        topmostRequested = previous;
    }

    public static int width() {
        return activeTarget().width;
    }

    public static int height() {
        return activeTarget().height;
    }

    public static long captures() {
        return totalCaptures;
    }

    public static long lastCaptureNanos() {
        return lastCaptureDurationNs;
    }

    public static boolean isBroken() {
        return broken;
    }

    public static Image blurred(float sigma) {
        Target t = activeTarget();
        Image raw = t.rawImage;
        if (broken || blurBroken || raw == null || sigma <= 0.004f) {
            return null;
        }
        float key = Math.round(sigma * 2f);
        t.blurLevels.beginCapture(t.captures);
        int hit = t.blurLevels.find(key, t.captures);
        if (hit >= 0 && t.blurSlots[hit].image != null) {
            t.blurLevels.touch(hit);
            return t.blurSlots[hit].image;
        }
        if (t.blurLevels.overBudget()) {
            int borrowed = t.blurLevels.nearest(key, t.captures);
            if (borrowed >= 0 && t.blurSlots[borrowed].image != null) {
                t.blurLevels.touch(borrowed);
                return t.blurSlots[borrowed].image;
            }
        }
        int slot = t.blurLevels.allocate(key, t.captures);
        return rebuildBlur(t, raw, sigma, key, slot);
    }

    public static Image blurredCached(float sigma) {
        Target t = activeTarget();
        Image raw = t.rawImage;
        if (broken || blurBroken || raw == null) {
            return null;
        }
        if (sigma <= 0.004f) {
            return raw;
        }
        float key = Math.round(sigma * 2f);
        t.blurLevels.beginCapture(t.captures);
        int hit = t.blurLevels.find(key, t.captures);
        if (hit >= 0 && t.blurSlots[hit].image != null) {
            t.blurLevels.touch(hit);
            return t.blurSlots[hit].image;
        }
        int borrowed = t.blurLevels.nearest(key, t.captures);
        if (borrowed >= 0 && t.blurSlots[borrowed].image != null) {
            t.blurLevels.touch(borrowed);
            return t.blurSlots[borrowed].image;
        }
        int stale = t.blurLevels.nearestStale(key, t.captures, STALE_BORROW_CAPTURES);
        if (stale >= 0 && t.blurSlots[stale].image != null) {
            t.blurLevels.touch(stale);
            return t.blurSlots[stale].image;
        }
        if (t.blurLevels.overBudget()) {
            int any = t.blurLevels.nearestStale(key, t.captures, Long.MAX_VALUE);
            if (any >= 0 && t.blurSlots[any].image != null) {
                t.blurLevels.touch(any);
                return t.blurSlots[any].image;
            }
        }
        int slot = t.blurLevels.allocate(key, t.captures);
        return rebuildBlur(t, raw, sigma, key, slot);
    }

    private static Image rebuildBlur(Target t, Image raw, float sigma, float key, int slotIdx) {
        if (slotIdx < 0 || t.width <= 0 || t.height <= 0 || boundContext == null || boundHiddenGl == null) {
            return null;
        }
        BlurSlot slot = t.blurSlots[slotIdx];
        try {
            if (!boundHiddenGl.makeCurrent()) {
                return null;
            }
            if (!ensureGpuSlot(slot, t.width, t.height)) {
                return null;
            }
            slot.closeImage();
            try (ImageFilter blur = ImageFilter.makeBlur(sigma, sigma, FilterTileMode.CLAMP);
                 Paint paint = new Paint().setImageFilter(blur)) {
                Canvas c = slot.surface.getCanvas();
                c.drawImage(raw, 0f, 0f, paint);
            }
            boundContext.flush(slot.surface);
            slot.image = slot.surface.makeImageSnapshot();
            if (slot.image == null) {
                return null;
            }
            t.blurLevels.markBuilt(slotIdx, key, t.captures);
            return slot.image;
        } catch (Throwable failure) {
            blurBroken = true;
            System.out.println(TAG + "GPU 预模糊构建失败，将退回逐面板模糊: " + failure);
            return null;
        }
    }

    public static Image bloom() {
        if (broken || bloomBroken || GlassBackdrop.bloomStrength() <= 0f) {
            return null;
        }
        Target t = activeTarget();
        if (t.rawImage == null || SkijaHost.isDisabled()) {
            return null;
        }
        if (t.bloomSlot.image != null && t.bloomBuiltAtCapture == t.captures) {
            return t.bloomSlot.image;
        }
        return rebuildBloom(t, t.rawImage);
    }

    public static Image bloomCached() {
        if (broken || bloomBroken || GlassBackdrop.bloomStrength() <= 0f) {
            return null;
        }
        Target t = activeTarget();
        if (t.rawImage == null || SkijaHost.isDisabled()) {
            return null;
        }
        if (t.bloomSlot.image != null && t.bloomBuiltAtCapture == t.captures) {
            return t.bloomSlot.image;
        }
        return null;
    }

    private static Image rebuildBloom(Target t, Image raw) {
        if (boundContext == null || boundHiddenGl == null || t.width <= 0 || t.height <= 0) {
            return null;
        }
        RuntimeEffect effect = bloomEffect();
        if (effect == null) {
            return null;
        }
        float sigma = Math.max(BLOOM_SIGMA_FLOOR, GlassBackdrop.blurSigma() * BLOOM_SIGMA_FACTOR);
        try {
            if (!boundHiddenGl.makeCurrent()) {
                return null;
            }
            if (!ensureGpuSlot(t.bloomSlot, t.width, t.height)) {
                return null;
            }
            if (t.bloomChild == null || t.bloomChildImage != raw) {
                if (t.bloomChild != null) {
                    t.bloomChild.close();
                }
                t.bloomChild = raw.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP);
                t.bloomChildImage = raw;
            }
            ByteBuffer uBuf = ByteBuffer.allocate(Math.max(16, effect.getUniformSize()))
                    .order(ByteOrder.LITTLE_ENDIAN);
            uBuf.putFloat(GlassBackdrop.BLOOM_THRESHOLD)
                    .putFloat(GlassBackdrop.BLOOM_WINDOW)
                    .putFloat(0f).putFloat(0f);
            t.bloomSlot.closeImage();
            try (Data uniforms = Data.makeFromBytes(uBuf.array());
                 Shader bright = effect.makeShader(uniforms, new Shader[]{t.bloomChild});
                 ImageFilter spread = ImageFilter.makeBlur(sigma, sigma, FilterTileMode.CLAMP);
                 Paint paint = new Paint().setImageFilter(spread)) {
                if (bright == null) {
                    bloomBroken = true;
                    return null;
                }
                paint.setShader(bright);
                t.bloomSlot.surface.getCanvas().drawRect(
                        Rect.makeXYWH(0f, 0f, (float) t.width, (float) t.height), paint);
            }
            boundContext.flush(t.bloomSlot.surface);
            t.bloomSlot.image = t.bloomSlot.surface.makeImageSnapshot();
            t.bloomBuiltAtCapture = t.captures;
            return t.bloomSlot.image;
        } catch (Throwable failure) {
            bloomBroken = true;
            t.bloomSlot.closeAll();
            return null;
        }
    }

    private static RuntimeEffect bloomEffect() {
        if (bloomEffect == null && !bloomEffectUnavailable) {
            try {
                bloomEffect = RuntimeEffect.makeForShader(GlassBackdrop.bloomSource());
            } catch (Throwable failure) {
                bloomEffectUnavailable = true;
            }
        }
        return bloomEffect;
    }

    private static boolean ensureGpuSlot(BlurSlot slot, int w, int h) {
        if (slot.surface != null && slot.width == w && slot.height == h) {
            return true;
        }
        slot.closeAll();
        ImageInfo info = new ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL, ColorSpace.getSRGB());
        slot.surface = Surface.makeRenderTarget(boundContext, true, info, 0, SurfaceOrigin.TOP_LEFT, null);
        if (slot.surface == null) {
            return false;
        }
        slot.width = w;
        slot.height = h;
        return true;
    }

    private static void releaseSkiaSideOnly() {
        if (boundHiddenGl != null) {
            boundHiddenGl.makeCurrent();
        }
        baseTarget.closeSkiaResources();
        topmostTarget.closeSkiaResources();
        if (uploadPixmap != null) {
            uploadPixmap.close();
            uploadPixmap = null;
        }
    }

    public static void invalidate() {
        GlassLiquidSurface.release();
        releaseSkiaSideOnly();
        AngelicaBackendBridge.deleteAsyncBackdropRing(baseTarget.asyncRing);
        AngelicaBackendBridge.deleteAsyncBackdropRing(topmostTarget.asyncRing);
        AngelicaBackendBridge.deleteBackdropFbo(baseTarget.fboState);
        AngelicaBackendBridge.deleteBackdropFbo(topmostTarget.fboState);
        if (scratchBottomUp != null) {
            MemoryUtil.memFree(scratchBottomUp);
            scratchBottomUp = null;
        }
        if (scratchTopDown != null) {
            MemoryUtil.memFree(scratchTopDown);
            scratchTopDown = null;
        }
        if (bloomEffect != null) {
            bloomEffect.close();
            bloomEffect = null;
        }
        bloomEffectUnavailable = false;
        boundContext = null;
        boundHiddenGl = null;
        topmostRequested = false;
        topmostAvailable = false;
        broken = false;
        blurBroken = false;
        bloomBroken = false;
        loggedFirstCapture = false;
        totalCaptures = 0L;
        lastCaptureStartNs = 0L;
        lastCaptureDurationNs = 0L;
        lastCaptureIncludedScreen = false;
    }
}
