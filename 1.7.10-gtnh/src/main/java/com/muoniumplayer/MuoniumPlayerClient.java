package com.muoniumplayer;

import com.muoniumplayer.api.OpenAPI;
import com.muoniumplayer.api.events.EventRender2D;
import com.muoniumplayer.api.features.ExtensionModule;
import com.muoniumplayer.api.features.ExtensionWidget;
import com.muoniumplayer.api.impl.OpenAPIImpl;
import com.muoniumplayer.api.impl.WindowResolutionImpl;
import com.muoniumplayer.api.interfaces.EventHandler;
import com.muoniumplayer.automix.ui.AutomixTransitionAnimation;
import com.muoniumplayer.compat.lwjgl2.Display;
import com.muoniumplayer.compat.lwjgl2.Keyboard;
import com.muoniumplayer.compat.mc.AmbientProbe;
import com.muoniumplayer.compat.mc.CineProbe;
import com.muoniumplayer.compat.mc.ListenerProbe;
import com.muoniumplayer.compat.mc.SpeakerManager;
import com.muoniumplayer.core.MuoniumPlayerExtension;
import com.muoniumplayer.core.MusicHotkeys;
import com.muoniumplayer.core.cine.CineDirector;
import com.muoniumplayer.core.ncm.music.CloudMusic;
import com.muoniumplayer.core.ncm.music.ExternalPlayback;
import com.muoniumplayer.core.ncm.music.FocusVolumeDucker;
import com.muoniumplayer.core.ncm.music.MusicSpin;
import com.muoniumplayer.core.ncm.music.acoustics.AcousticsRuntime;
import com.muoniumplayer.core.ncm.music.acoustics.SceneAcoustics;
import com.muoniumplayer.core.ncm.music.ambient.AmbientMusicController;
import com.muoniumplayer.core.ncm.music.ambient.AmbientSettings;
import com.muoniumplayer.core.rendering.DownloadDynamicIsland;
import com.muoniumplayer.core.rendering.animation.Interpolations;
import com.muoniumplayer.core.rendering.rendersystem.RenderSystem;
import com.muoniumplayer.core.screens.GuiAnnouncements;
import com.muoniumplayer.core.screens.GuiUpdateNotice;
import com.muoniumplayer.core.screens.RenderLayerNotice;
import com.muoniumplayer.core.screens.ncm.IslandSearchOverlay;
import com.muoniumplayer.core.screens.ncm.NCMScreen;
import com.muoniumplayer.core.update.AnnouncementChecker;
import com.muoniumplayer.core.update.GameRestart;
import com.muoniumplayer.core.update.UpdateChecker;
import com.muoniumplayer.core.utils.KeyboardUtils;
import com.muoniumplayer.render.skija.SkijaHost;
import com.muoniumplayer.render.skija.SkijaNatives;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.settings.KeyBinding;

import java.util.List;

/**
 * GTNH 1.7.10 原生客户端主体。
 *
 * <p>与 1.20.1–26.3 树共享全部业务层（{@code muonium-common} / {@code mpparty-common} / {@code mpserver-core}），
 * 此类只负责 1.7.10 按键、客户端 Tick、HUD 渲染、界面覆盖层与停用提示桥接。</p>
 */
public final class MuoniumPlayerClient {

    public static final String MOD_ID = "muonium";
    public static final String MOD_NAME = "MuoniumPlayer";
    public static final String MOD_VERSION = "2.7.1";
    public static final String MC_VERSION = "1.7.10";

    private static volatile String loaderId = "gtnh";

    public static void setLoaderId(String id) {
        if (id != null && !id.trim().isEmpty()) {
            loaderId = id.trim();
        }
    }

    public static String loaderId() {
        return loaderId;
    }

    public static final String KEY_CATEGORY = "key.categories.muonium";

    public static KeyBinding keyOpenMusic;
    public static KeyBinding keyPreviousTrack;
    public static KeyBinding keyNextTrack;
    public static KeyBinding keyVolumeUp;
    public static KeyBinding keyVolumeDown;
    public static KeyBinding keyTogglePause;
    public static KeyBinding keyQuickSearch;
    public static KeyBinding keyAmbientNow;
    public static KeyBinding keySpeakerPlace;

    private static final MuoniumPlayerClient INSTANCE = new MuoniumPlayerClient();

    private OpenAPIImpl api;
    private static boolean hudRenderDisabled;
    private static boolean screenRenderDisabled;
    private static boolean noticeRenderDisabled;

    private boolean devTriggerUsed;
    private long devTriggerSeenAt;
    private long devTriggerDelayNanos;

    private MuoniumPlayerClient() {
    }

    public static MuoniumPlayerClient getInstance() {
        return INSTANCE;
    }

    /** 构造 9 个 1.7.10 可重绑定按键（默认键码直接使用 LWJGL2 码值）。 */
    public static List<KeyBinding> createKeyBindings() {
        keyOpenMusic = new KeyBinding("key.muonium.open_music", Keyboard.KEY_RSHIFT, KEY_CATEGORY);
        keyPreviousTrack = new KeyBinding("key.muonium.previous_track", Keyboard.KEY_PRIOR, KEY_CATEGORY);
        keyNextTrack = new KeyBinding("key.muonium.next_track", Keyboard.KEY_NEXT, KEY_CATEGORY);
        keyVolumeUp = new KeyBinding("key.muonium.volume_up", Keyboard.KEY_ADD, KEY_CATEGORY);
        keyVolumeDown = new KeyBinding("key.muonium.volume_down", Keyboard.KEY_SUBTRACT, KEY_CATEGORY);
        keyTogglePause = new KeyBinding("key.muonium.toggle_pause", Keyboard.KEY_MULTIPLY, KEY_CATEGORY);
        keyQuickSearch = new KeyBinding("key.muonium.quick_search", Keyboard.KEY_F, KEY_CATEGORY);
        keyAmbientNow = new KeyBinding("key.muonium.ambient_now", Keyboard.KEY_NONE, KEY_CATEGORY);
        keySpeakerPlace = new KeyBinding("key.muonium.speaker_place", Keyboard.KEY_NONE, KEY_CATEGORY);
        return List.of(
                keyOpenMusic, keyPreviousTrack, keyNextTrack,
                keyVolumeUp, keyVolumeDown, keyTogglePause,
                keyQuickSearch, keyAmbientNow, keySpeakerPlace
        );
    }

    public void init() {
        logRuntimeEnvironment();
        this.api = new OpenAPIImpl();
        OpenAPI.setInstance(this.api);
        MuoniumPlayerExtension.getInstance().init(this.api);
        UpdateChecker.beginCheck(MOD_VERSION, MC_VERSION, loaderId);
        AnnouncementChecker.beginFetch(MOD_VERSION, MC_VERSION, loaderId);
        SpeakerManager.init();
    }

    public boolean isReady() {
        return this.api != null;
    }

    public void onClientTick(Minecraft mc) {
        if (this.api == null || mc == null) {
            return;
        }

        com.muoniumplayer.core.thirdparty.GnetumCompat.clientTick(
                mc.thePlayer != null && mc.theWorld != null, this.api);

        for (EventHandler handler : this.api.getEventHandlers()) {
            handler.onLoop();
        }

        for (ExtensionModule module : this.api.getModules()) {
            EventHandler moduleHandler = module.getEventHandler();
            if (moduleHandler != null) {
                moduleHandler.onLoop();
            }
            if (module.isEnabled()) {
                module.onTick();
            }
        }

        // ---- 陀螺模式 ----
        float spinYaw = MusicSpin.onClientTick(
                mc.thePlayer != null,
                mc.thePlayer == null ? 0f : mc.thePlayer.rotationYaw,
                mc.thePlayer == null ? 0f : mc.thePlayer.rotationPitch);
        if (mc.thePlayer != null && !Float.isNaN(spinYaw)) {
            mc.thePlayer.rotationYaw = spinYaw;
        }
        float spinPitch = MusicSpin.cameraPitchOverride();
        if (mc.thePlayer != null && !Float.isNaN(spinPitch)) {
            mc.thePlayer.rotationPitch = spinPitch;
        }

        // ---- 主菜单自动提示（兼容原版 GuiMainMenu 与 GTNH CustomMainMenu） ----
        GuiUpdateNotice.tickAutoShow(mc);
        GuiAnnouncements.tickAutoShow(mc);
        GameRestart.tick(mc::shutdown, mc.theWorld == null);
        devOpenPlayerEntry(mc);

        // ---- 系统播放器镜像（SMTC）与失焦降音 ----
        ExternalPlayback.onClientTick();
        FocusVolumeDucker.onClientTick(Display.isActive());

        // ---- 场景声学与虚拟音箱 ----
        SpeakerManager.tick();
        AcousticsRuntime.onClientTick(ListenerProbe.of(mc));
        if (mc.thePlayer != null) {
            final float lpYaw = mc.thePlayer.rotationYaw * ((float) Math.PI / 180f);
            final float lpPitch = mc.thePlayer.rotationPitch * ((float) Math.PI / 180f);
            final double eyeY = mc.thePlayer.posY - (mc.thePlayer.yOffset - 1.62D);
            SceneAcoustics.setListenerPose(
                    mc.thePlayer.posX, eyeY, mc.thePlayer.posZ,
                    (float) (-Math.sin(lpYaw) * Math.cos(lpPitch)),
                    (float) (-Math.sin(lpPitch)),
                    (float) (Math.cos(lpYaw) * Math.cos(lpPitch)),
                    (float) (-Math.sin(lpYaw) * Math.sin(lpPitch)),
                    (float) Math.cos(lpPitch),
                    (float) (Math.cos(lpYaw) * Math.sin(lpPitch)));
        }

        // ---- 环境智能选曲（关闭时跳过方块与实体包围盒采样，避免 GTNH 基地主线程空耗） ----
        AmbientMusicController.onClientTick(
                AmbientSettings.isEnabled() ? AmbientProbe.captureOrNull(mc) : null);

        // ---- 可配置快捷键（未打开任何 GUI 时触发） ----
        if (keyOpenMusic != null) {
            if (mc.thePlayer != null && mc.currentScreen == null) {
                if (keyOpenMusic.isPressed()) {
                    MuoniumPlayerExtension.getInstance().musicPlayerModule.setEnabled(true);
                }
                if (keyPreviousTrack.isPressed()
                        && CloudMusic.hasPlaybackClock()
                        && CloudMusic.currentlyPlaying != null) {
                    CloudMusic.prev();
                }
                if (keyNextTrack.isPressed()
                        && CloudMusic.hasPlaybackClock()
                        && CloudMusic.currentlyPlaying != null) {
                    CloudMusic.next();
                }
                if (keyVolumeUp.isPressed()) {
                    CloudMusic.adjustVolume(.05f);
                }
                if (keyVolumeDown.isPressed()) {
                    CloudMusic.adjustVolume(-.05f);
                }
                if (keyTogglePause.isPressed()) {
                    MusicHotkeys.togglePlayback();
                }
                if (keyQuickSearch.isPressed()) {
                    if (!isDefaultBinding(keyQuickSearch) || KeyboardUtils.isCtrlKeyDown()) {
                        IslandSearchOverlay.toggle();
                    }
                }
                if (keyAmbientNow.isPressed()) {
                    MusicHotkeys.triggerAmbientNow();
                }
                if (keySpeakerPlace.isPressed()) {
                    SpeakerManager.toggle();
                }
            } else {
                drainKey(keyOpenMusic);
                drainKey(keyPreviousTrack);
                drainKey(keyNextTrack);
                drainKey(keyVolumeUp);
                drainKey(keyVolumeDown);
                drainKey(keyTogglePause);
                drainKey(keyQuickSearch);
                drainKey(keyAmbientNow);
                drainKey(keySpeakerPlace);
            }
        }

        // ---- 卡点运镜 ----
        if (mc.mouseHelper != null && (mc.mouseHelper.deltaX != 0 || mc.mouseHelper.deltaY != 0)) {
            CineProbe.onRelativeMove(mc.mouseHelper.deltaX, mc.mouseHelper.deltaY);
        }
        CineDirector.onClientTick(CineProbe.of(mc));
        CineProbe.sync();
    }

    private static void drainKey(KeyBinding binding) {
        if (binding == null) return;
        while (binding.isPressed()) {
            // drain queued presses while GUI is open
        }
    }

    private static boolean isDefaultBinding(KeyBinding binding) {
        try {
            return binding.getKeyCode() == binding.getKeyCodeDefault();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static void logRuntimeEnvironment() {
        System.out.println("[MuoniumPlayer/runtime] mc=" + MC_VERSION
                + " | loader=" + loaderId
                + " | os.name=" + System.getProperty("os.name", "")
                + " | os.arch=" + System.getProperty("os.arch", "")
                + " | java=" + System.getProperty("java.version", "")
                + " | vm=" + System.getProperty("java.vm.name", "")
                + " | 判定平台=" + SkijaNatives.mappedPlatform()
                + " | 伴生包目录=" + SkijaNatives.nativeRoot().getAbsolutePath());
    }

    public void onRenderLayerNotice(boolean onScreen) {
        if (noticeRenderDisabled) return;
        try {
            RenderLayerNotice.draw(onScreen);
        } catch (Throwable t) {
            noticeRenderDisabled = true;
            System.err.println("[MuoniumPlayer] 停用提示渲染已关闭：" + t);
        }
    }

    private static void reportRenderFailure(String where, Throwable t) {
        System.err.println("[MuoniumPlayer] " + where + " 渲染已关闭：" + t);
        t.printStackTrace();
    }

    private void inSkijaFrame(Runnable draw) {
        if (SkijaHost.beginFrame() == null) {
            return;
        }
        try {
            draw.run();
        } finally {
            SkijaHost.endFrame();
        }
    }

    public void onHudRender() {
        if (this.api == null || hudRenderDisabled) return;
        // 在开启 Skija 帧与 GL 快照之前先判普通界面跳过条件，避免打开背包/机器/NEI 时每帧空跑渲染
        Minecraft mc = Minecraft.getMinecraft();
        GuiScreen open = mc == null ? null : mc.currentScreen;
        if (open != null && !(open instanceof NCMScreen)
                && !isHudEditorScreen(open)
                && !DownloadDynamicIsland.isDownloadActive()
                && !DownloadDynamicIsland.needsTrackNoticeOverlay()) {
            SkijaHost.invalidateSdlHudCache();
            return;
        }
        if (open == null && SkijaHost.tryCompositeCachedSdlHud()) {
            return;
        }
        try {
            inSkijaFrame(this::onHudRenderUnguarded);
        } catch (Throwable t) {
            hudRenderDisabled = true;
            reportRenderFailure("HUD", t);
        }
    }

    private static boolean isHudEditorScreen(GuiScreen screen) {
        return screen instanceof com.muoniumplayer.core.screens.hudstudio.HudStudioScreen;
    }

    private void onHudRenderUnguarded() {
        api.getGLStateManager().pushAttrib();
        api.getGLStateManager().pushMatrix();
        try {
            EventRender2D renderEvent = new EventRender2D(new WindowResolutionImpl());
            for (EventHandler handler : this.api.getEventHandlers()) {
                handler.onRender2D(renderEvent);
            }
            for (ExtensionModule module : this.api.getModules()) {
                EventHandler moduleHandler = module.getEventHandler();
                if (moduleHandler != null) {
                    moduleHandler.onRender2D(renderEvent);
                }
            }
            for (ExtensionWidget widget : this.api.getWidgets()) {
                if (widget.renderPredicate()) {
                    widget.render();
                }
            }
            com.muoniumplayer.render.skija.GlassBackdropProbe.renderIfDebugging();
        } finally {
            try {
                api.getGLStateManager().popMatrix();
            } catch (Throwable ignored) {
            }
            try {
                api.getGLStateManager().popAttrib();
            } catch (Throwable ignored) {
            }
        }
    }

    private void devOpenPlayerEntry(Minecraft mc) {
        if (devTriggerUsed) return;
        java.io.File trigger = com.muoniumplayer.core.settings.ConfigPaths.DEV_OPEN_PLAYER;
        if (!trigger.isFile()) return;
        GuiScreen current = mc.currentScreen;
        boolean atMainMenu = GuiAnnouncements.isMainMenu(current);
        boolean inGameIdle = current == null && mc.theWorld != null && mc.thePlayer != null;
        if (!atMainMenu && !inGameIdle) return;
        if (!devTriggerReadyToFire(trigger)) return;
        devTriggerUsed = true;
        try {
            java.nio.file.Files.delete(trigger.toPath());
        } catch (java.io.IOException stuck) {
            System.out.println("[MuoniumPlayer] dev_open_player 删不掉，本次启动不再触发: " + stuck);
        }
        com.muoniumplayer.core.screens.onboarding.OnboardingManager.openPlayerEntry();
    }

    private boolean devTriggerReadyToFire(java.io.File trigger) {
        if (devTriggerSeenAt == 0L) {
            devTriggerSeenAt = System.nanoTime();
            devTriggerDelayNanos = readDelaySeconds(trigger) * 1_000_000_000L;
        }
        return System.nanoTime() - devTriggerSeenAt >= devTriggerDelayNanos;
    }

    private static long readDelaySeconds(java.io.File trigger) {
        try {
            String text = new String(java.nio.file.Files.readAllBytes(trigger.toPath()),
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) return 0;
            return Math.max(0L, Math.min(600L, Long.parseLong(text)));
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public void onScreenRendered(GuiScreen screen) {
        if (this.api == null) return;
        try {
            if (screenRenderDisabled) return;
            DownloadDynamicIsland.maintainMusicCardContext();
            boolean editorOrOtherUi = screen != null && !(screen instanceof NCMScreen);
            if (editorOrOtherUi && !DownloadDynamicIsland.isDownloadActive()
                    && !DownloadDynamicIsland.needsChatOverlay()
                    && !DownloadDynamicIsland.needsTrackNoticeOverlay()) {
                return;
            }
            if (screen instanceof NCMScreen && !DownloadDynamicIsland.needsScreenOverlay()
                    && !AutomixTransitionAnimation.hasStandaloneOverlay()) {
                return;
            }
            inSkijaFrame(() -> onScreenRenderedUnguarded(screen));
        } catch (Throwable t) {
            screenRenderDisabled = true;
            reportRenderFailure("GuiScreen 覆盖层", t);
        }
    }

    private void onScreenRenderedUnguarded(GuiScreen screen) {
        RenderSystem.refreshResolution();
        Interpolations.calcFrameDelta();
        SkijaHost.captureTopmostBackdrop();
        boolean editorOrOtherUi = screen != null && !(screen instanceof NCMScreen);
        if (DownloadDynamicIsland.isDownloadActive() || !editorOrOtherUi
                || DownloadDynamicIsland.needsChatOverlay()
                || DownloadDynamicIsland.needsTrackNoticeOverlay()) {
            DownloadDynamicIsland.render();
        }
        if (!editorOrOtherUi) {
            AutomixTransitionAnimation.render();
        }
    }
}
