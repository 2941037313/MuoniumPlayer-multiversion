package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.lyrics3d.LyricGlyphAtlas;
import com.muoniumplayer.core.lyrics3d.WorldLyricsRenderer;
import com.muoniumplayer.core.lyrics3d.WorldLyricsSettings;
import com.muoniumplayer.core.lyrics3d.WorldLyricsState;
import com.muoniumplayer.core.settings.HudConfig;
import com.muoniumplayer.core.utils.logging.LogManager;
import com.muoniumplayer.core.utils.logging.Logger;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 3D 世界歌词树侧桥（GTNH 1.7.10）。
 *
 * <p>入口：
 * <ul>
 *   <li>{@link #worldRenderEnd(float)}：挂在 Forge {@code RenderWorldLastEvent}；</li>
 *   <li>{@link #hudPhaseDraw()}：挂在 Forge {@code RenderGameOverlayEvent.Pre(ALL)}
 *       （Angelica / OptiFine 光影包激活且开启「更激进的适配」时，将绘制推迟到光影后处理合成之后）。</li>
 * </ul>
 * 投影采用纯 FOV 透视矩阵（天然剔除 bobHurt/bobView 摇晃），并保存/恢复全部触及的 GL3.2 状态。</p>
 */
@Lwjgl3Aware
public final class WorldLyricsBridge {

    private static final Logger logger = LogManager.getLogger("MuoniumPlayer/WorldLyrics");

    static final boolean TRACE = Boolean.getBoolean("muonium.debug.worldLyrics");
    private static final Set<String> TRACED_ONCE = ConcurrentHashMap.newKeySet();

    private static boolean broken;
    private static boolean hostInstalled;
    private static long lastRenderEndNanos;
    private static boolean tracedShaderActive;
    private static boolean tracedHudDraw;
    private static boolean hudFailureLogged;
    private static int hudDrawMisses;

    static volatile WorldLyricsSettings currentSettings;

    // HUD 阶段延迟绘制捕获的本帧世界视角 + 复用矩阵/状态暂存避免每帧分配
    private static final float[] hudProjection = new float[16];
    private static final float[] hudBasePose = new float[16];
    private static final float[] projScratch = new float[16];
    private static final float[] viewScratch = new float[16];
    private static final int[] colorMaskScratch = new int[4];
    private static boolean samplerCapChecked;
    private static boolean samplerCapAvailable;
    private static CameraAccess hudCamera;
    private static boolean hudValid;

    private WorldLyricsBridge() {
    }

    static void traceOnce(String msg) {
        if (!TRACE || !TRACED_ONCE.add(msg)) {
            return;
        }
        System.out.println("[WorldLyrics/trace] " + msg);
    }

    public static void install() {
        if (hostInstalled) {
            return;
        }
        hostInstalled = true;
        try {
            LyricGlyphAtlas.setHost(LyricGlyphAtlasBridge.INSTANCE);
        } catch (Throwable t) {
            logger.error("3D 歌词字形图集宿主装配失败", t);
        }
    }

    /** 挂接在 {@code RenderWorldLastEvent}。 */
    public static void worldRenderEnd(float partialTicks) {
        if (!HudConfig.worldLyricsEnabled) {
            WorldLyricsRenderer.releaseResources();
        }
        if (broken || !HudConfig.worldLyricsEnabled) {
            hudValid = false;
            return;
        }
        long now = System.nanoTime();
        if (now - lastRenderEndNanos < 500_000L) {
            return;
        }
        lastRenderEndNanos = now;
        hudValid = false;
        install();

        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null || mc.theWorld == null) {
                return;
            }
            CameraAccess cam = CameraAccess.capture(partialTicks);
            if (cam == null || cam.windowWidth() <= 0 || cam.windowHeight() <= 0) {
                return;
            }

            ShaderPackProbe.refresh();
            if (tracedHudDraw && !HudConfig.worldLyricsHudDraw) {
                WorldLyricsRenderer.clearBrokenLatch();
                hudDrawMisses = 0;
            }
            tracedHudDraw = HudConfig.worldLyricsHudDraw;
            if (TRACE) {
                boolean shaderNow = ShaderPackProbe.isActive();
                if (shaderNow != tracedShaderActive) {
                    tracedShaderActive = shaderNow;
                    System.out.println("[WorldLyrics/trace] 光影包状态切换 → " + (shaderNow ? "光影激活" : "无光影"));
                }
            }

            float[] proj = projScratch;
            float[] view = viewScratch;
            buildMatrices(mc, cam, proj, view);

            if (ShaderPackProbe.isActive() && HudConfig.worldLyricsHudDraw) {
                System.arraycopy(proj, 0, hudProjection, 0, 16);
                System.arraycopy(view, 0, hudBasePose, 0, 16);
                hudCamera = cam;
                hudValid = true;
                if (hudDrawMisses < 12) {
                    hudDrawMisses++;
                    return;
                }
                if (hudDrawMisses == 12) {
                    hudDrawMisses++;
                    WorldLyricsRenderer.clearBrokenLatch();
                    logger.warn("3D 歌词 HUD 直画连续 12 帧未完成，已回退至世界阶段绘制");
                }
            } else {
                hudDrawMisses = 0;
            }
            hudValid = false;

            renderWithSavedGlState(proj, view, cam);
        } catch (Throwable t) {
            broken = true;
            logger.error("3D 歌词渲染失败，已整体停用（重启游戏恢复）", t);
        }
    }

    /** 挂接在 {@code RenderGameOverlayEvent.Pre}（仅在光影激活 + HUD 直画开关打开时工作）。 */
    public static void hudPhaseDraw() {
        if (!HudConfig.worldLyricsEnabled) {
            WorldLyricsRenderer.releaseResources();
        }
        if (broken || !HudConfig.worldLyricsEnabled || !hudValid) {
            return;
        }
        hudValid = false;
        CameraAccess cam = hudCamera;
        hudCamera = null;
        if (cam == null || !ShaderPackProbe.isActive() || !HudConfig.worldLyricsHudDraw) {
            hudDrawMisses = 0;
            return;
        }
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null || mc.theWorld == null) {
                WorldLyricsRenderer.releaseResources();
                return;
            }
            if (renderWithSavedGlState(hudProjection, hudBasePose, cam)) {
                hudDrawMisses = 0;
            }
        } catch (Throwable t) {
            if (!hudFailureLogged) {
                hudFailureLogged = true;
                logger.warn("3D 歌词 HUD 阶段直画失败（本帧跳过，12 帧后回退世界阶段）", t);
            }
        }
    }

    static void buildMatrices(Minecraft mc, CameraAccess cam, float[] outProj, float[] outView) {
        float aspect = cam.windowWidth() / (float) Math.max(1, cam.windowHeight());
        float farPlane = Math.max(256f, (mc != null && mc.gameSettings != null
                ? mc.gameSettings.renderDistanceChunks * 16f : 128f) * 2.0f);
        WorldBillboard.Mat4.perspective(outProj, (float) cam.fovDeg(), aspect, 0.05f, farPlane);

        WorldBillboard.Mat4.identity(outView);
        if (cam.rollDeg() != 0f) {
            WorldBillboard.Mat4.rotateZ(outView, (float) Math.toRadians(cam.rollDeg()));
        }
        WorldBillboard.Mat4.rotateX(outView, (float) Math.toRadians(cam.pitchDeg()));
        WorldBillboard.Mat4.rotateY(outView, (float) Math.toRadians(cam.yawDeg() + 180.0));
    }

    private static boolean renderWithSavedGlState(float[] proj, float[] view, CameraAccess cam) {
        WorldLyricsSettings settings = WorldLyricsSettings.snapshot();
        if (!settings.enabled) {
            return true;
        }
        com.muoniumplayer.core.screens.hud.HudSettingsModel.syncWorldLyricsQuality();
        if (!WorldLyricsState.hasLyrics()) {
            WorldLyricsRenderer.releaseResources();
            return true;
        }

        boolean profile = com.muoniumplayer.render.skija.SkijaHost.isProfiling();
        long tStart = profile ? System.nanoTime() : 0L;

        if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
            WorldLyricsBridge.currentSettings = settings;
            try {
                if (settings.huiguang) {
                    WorldBillboard.prewarmTextures();
                }
                if (!WorldBillboard.INSTANCE.begin(proj, view, cam.eyeX(), cam.eyeY(), cam.eyeZ())) {
                    return false;
                }
                try {
                    return WorldLyricsRenderer.render(WorldLyricsState.get(), cam, settings,
                            WorldBillboard.INSTANCE, System.nanoTime());
                } finally {
                    WorldBillboard.INSTANCE.end();
                }
            } finally {
                WorldLyricsBridge.currentSettings = null;
                if (profile) {
                    com.muoniumplayer.render.skija.SkijaHost.recordWorldLyricsNanos(System.nanoTime() - tStart);
                }
            }
        }

        // 保存受影响的 GL 3.2 状态，防止污染 Angelica / 原版管线
        int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int prevActiveTex = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int prevTex0 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        if (!samplerCapChecked) {
            samplerCapChecked = true;
            samplerCapAvailable = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_sampler_objects;
        }
        boolean hasSamplers = samplerCapAvailable;
        int prevSampler0 = hasSamplers ? GL11.glGetInteger(GL33.GL_SAMPLER_BINDING) : 0;

        boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
        int prevSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
        int prevDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int prevSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
        int prevDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
        boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        boolean prevCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean prevScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        int[] cm = colorMaskScratch;
        GL11.glGetIntegerv(GL11.GL_COLOR_WRITEMASK, cm);
        boolean maskR = cm[0] != 0;
        boolean maskG = cm[1] != 0;
        boolean maskB = cm[2] != 0;
        boolean maskA = cm[3] != 0;

        WorldLyricsBridge.currentSettings = settings;
        try {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(true, true, true, true);
            if (settings.huiguang) {
                WorldBillboard.prewarmTextures();
            }
            if (!WorldBillboard.INSTANCE.begin(proj, view, cam.eyeX(), cam.eyeY(), cam.eyeZ())) {
                return false;
            }
            try {
                return WorldLyricsRenderer.render(WorldLyricsState.get(), cam, settings,
                        WorldBillboard.INSTANCE, System.nanoTime());
            } finally {
                WorldBillboard.INSTANCE.end();
            }
        } finally {
            WorldLyricsBridge.currentSettings = null;
            GL20.glUseProgram(prevProg);
            GL30.glBindVertexArray(prevVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex0);
            if (hasSamplers) {
                GL33.glBindSampler(0, prevSampler0);
            }
            GL13.glActiveTexture(prevActiveTex);
            if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
            GL14.glBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
            if (prevDepth) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(prevDepthMask);
            if (prevCull) GL11.glEnable(GL11.GL_CULL_FACE); else GL11.glDisable(GL11.GL_CULL_FACE);
            if (prevScissor) GL11.glEnable(GL11.GL_SCISSOR_TEST); else GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL11.glColorMask(maskR, maskG, maskB, maskA);
            if (profile) {
                com.muoniumplayer.render.skija.SkijaHost.recordWorldLyricsNanos(System.nanoTime() - tStart);
            }
        }
    }
}
