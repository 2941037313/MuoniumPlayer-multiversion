package com.muoniumplayer.loader.gtnh;

import com.muoniumplayer.MuoniumPlayerClient;
import com.muoniumplayer.compat.mc.CineProbe;
import com.muoniumplayer.compat.mc.GuiScreen;
import com.muoniumplayer.compat.mc.SpeakerRenderBridge;
import com.muoniumplayer.compat.mc.WorldLyricsBridge;
import com.muoniumplayer.core.screens.TitleMenuAnnouncementButton;
import com.muoniumplayer.party.lan.LanNetForge1710;
import com.muoniumplayer.party.net.MpNetForge1710;
import cpw.mods.fml.client.registry.ClientRegistry;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.eventhandler.EventPriority;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.InputEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.common.MinecraftForge;
import org.lwjglx.input.Keyboard;
import org.lwjglx.input.Mouse;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * 隔离在客户端侧的 Forge 1.7.10 事件与按键注册（确保专用服务端绝不触碰任何客户端类）。
 */
@Lwjgl3Aware
final class ClientHooks {

    private ClientHooks() {
    }

    static void preInit() {
        for (KeyBinding kb : MuoniumPlayerClient.createKeyBindings()) {
            ClientRegistry.registerKeyBinding(kb);
        }
        WorldLyricsBridge.install();
        MpNetForge1710.register();
        LanNetForge1710.register();
    }

    static void init() {
        MuoniumPlayerClient.setLoaderId("gtnh");
        MuoniumPlayerClient.getInstance().init();
        ClientEventBridge bridge = new ClientEventBridge();
        MinecraftForge.EVENT_BUS.register(bridge);
        FMLCommonHandler.instance().bus().register(bridge);
        bridge.installAngelicaPostHudHook();
    }

    static void onServerStarting(FMLServerStartingEvent event, Path configDir) {
        LanNetForge1710.onServerStarting(event, configDir);
    }

    static void onServerStopped(FMLServerStoppedEvent event) {
        LanNetForge1710.onServerStopped(event);
    }

    public static final class ClientEventBridge {

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event.phase != TickEvent.Phase.END) {
                return;
            }
            MuoniumPlayerClient.getInstance().onClientTick(Minecraft.getMinecraft());
        }

        @SubscribeEvent
        public void onKeyInput(InputEvent.KeyInputEvent event) {
            int key = Keyboard.getEventKey();
            if (key != 0) {
                CineProbe.onKey(key, Keyboard.getEventKeyState() ? 1 : 0);
            }
        }

        @SubscribeEvent
        public void onMouseInput(InputEvent.MouseInputEvent event) {
            int btn = Mouse.getEventButton();
            if (btn >= 0) {
                CineProbe.onButton(btn, Mouse.getEventButtonState() ? 1 : 0);
            }
            int wheel = Mouse.getEventDWheel();
            if (wheel != 0) {
                CineProbe.onScroll(0.0, wheel / 120.0);
            }
            int dx = Mouse.getEventDX();
            int dy = Mouse.getEventDY();
            if (dx != 0 || dy != 0) {
                CineProbe.onRelativeMove(dx, dy);
            }
        }

        @SubscribeEvent
        public void onRenderWorldLast(RenderWorldLastEvent event) {
            WorldLyricsBridge.worldRenderEnd(event.partialTicks);
            SpeakerRenderBridge.render(event.partialTicks);
        }

        @SubscribeEvent
        public void onRenderOverlayPre(RenderGameOverlayEvent.Pre event) {
            if (event.type == RenderGameOverlayEvent.ElementType.ALL) {
                WorldLyricsBridge.hudPhaseDraw();
            }
        }

        private boolean angelicaPostHudHooked;
        private Field angelicaHudCacheOverrideField;
        private boolean hudRenderedInOverlayEvent;

        /**
         * 适配 Angelica 2.x 的 {@code HUDCaching}：开启 HUD 缓存时 {@code RenderGameOverlayEvent.Post}
         * 会被重定向到离屏缓存 FBO 且被限频到 20 FPS，且玻璃毛玻璃会采到纯黑透明底。
         * 注册 {@code ClientEventType.POST_RENDER_HUD} 监听器后，仅在缓存重定向期间跳过
         * {@code RenderGameOverlayEvent.Post}，改在缓存 HUD 合成回主帧缓冲后以全帧率绘制。
         */
        void installAngelicaPostHudHook() {
            try {
                Class<?> hudCachingClass = Class.forName("com.gtnewhorizons.angelica.hudcaching.HUDCaching");
                Field overrideField = hudCachingClass.getField("renderingCacheOverride");

                Class<?> clientEventClass = Class.forName("com.gtnewhorizons.angelica.event.ClientEvent");
                Class<?> eventTypeClass = Class.forName("com.gtnewhorizons.angelica.event.ClientEventType");
                Object bus = clientEventClass.getField("BUS").get(null);
                Field eventField = clientEventClass.getField("event");
                Object postRenderHud = eventTypeClass.getField("POST_RENDER_HUD").get(null);

                Class<?> eventBusInterface = Class.forName(
                        "com.gtnewhorizons.angelica.shadow.net.minecraftforge.eventbus.api.bus.EventBus");
                Method addListener = eventBusInterface.getMethod("addListener", Consumer.class);
                Consumer<Object> listener = evt -> {
                    try {
                        if (eventField.get(evt) == postRenderHud) {
                            onAngelicaPostRenderHud();
                        }
                    } catch (Throwable ignored) {
                    }
                };
                addListener.invoke(bus, listener);
                this.angelicaHudCacheOverrideField = overrideField;
                this.angelicaPostHudHooked = true;
            } catch (Throwable ignored) {
                // 无 Angelica 2.x（原版 1.7.10 或 Angelica 1.x）：维持标准 RenderGameOverlayEvent.Post
                this.angelicaHudCacheOverrideField = null;
                this.angelicaPostHudHooked = false;
            }
        }

        private boolean isAngelicaHudCacheOverride() {
            if (!angelicaPostHudHooked || angelicaHudCacheOverrideField == null) {
                return false;
            }
            try {
                return angelicaHudCacheOverrideField.getBoolean(null);
            } catch (Throwable ignored) {
                return false;
            }
        }

        private void onAngelicaPostRenderHud() {
            if (hudRenderedInOverlayEvent) {
                hudRenderedInOverlayEvent = false;
                return;
            }
            MuoniumPlayerClient.getInstance().onHudRender();
            MuoniumPlayerClient.getInstance().onRenderLayerNotice(false);
        }

        @SubscribeEvent
        public void onRenderOverlayPost(RenderGameOverlayEvent.Post event) {
            if (event.type == RenderGameOverlayEvent.ElementType.ALL) {
                if (isAngelicaHudCacheOverride()) {
                    return;
                }
                hudRenderedInOverlayEvent = true;
                MuoniumPlayerClient.getInstance().onHudRender();
                MuoniumPlayerClient.getInstance().onRenderLayerNotice(false);
            }
        }

        /**
         * 拦截所有 MuoniumPlayer 自有界面（继承 {@link GuiScreen}）的绘制，
         * 将其完整包在 {@code SkijaHost.beginFrame/endFrame} 中，避免修改原版 Screen。
         */
        @SubscribeEvent(priority = EventPriority.LOWEST)
        public void onDrawScreenPre(GuiScreenEvent.DrawScreenEvent.Pre event) {
            if (event.gui instanceof GuiScreen muScreen) {
                muScreen.renderWithSkija(event.mouseX, event.mouseY, event.renderPartialTicks);
                event.setCanceled(true);
            }
        }

        @SubscribeEvent
        public void onDrawScreenPost(GuiScreenEvent.DrawScreenEvent.Post event) {
            MuoniumPlayerClient.getInstance().onScreenRendered(event.gui);
            MuoniumPlayerClient.getInstance().onRenderLayerNotice(true);
        }

        @SubscribeEvent
        @SuppressWarnings("unchecked")
        public void onInitGuiPost(GuiScreenEvent.InitGuiEvent.Post event) {
            if (TitleMenuAnnouncementButton.appliesTo(event.gui) && event.buttonList != null) {
                event.buttonList.add(TitleMenuAnnouncementButton.create());
            }
        }

        @SubscribeEvent
        public void onActionPerformedPost(GuiScreenEvent.ActionPerformedEvent.Post event) {
            TitleMenuAnnouncementButton.handleClick(event.gui, event.button);
        }
    }
}
