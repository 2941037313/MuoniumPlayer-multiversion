package com.muoniumplayer.api.impl;

import com.muoniumplayer.api.OpenAPI;
import com.muoniumplayer.api.features.ExtensionModule;
import com.muoniumplayer.api.features.ExtensionScreen;
import com.muoniumplayer.api.features.ExtensionWidget;
import com.muoniumplayer.api.interfaces.EventHandler;
import com.muoniumplayer.api.interfaces.modules.values.ValueManager;
import com.muoniumplayer.api.interfaces.render.FontUtil;
import com.muoniumplayer.api.interfaces.render.GLStateManager;
import com.muoniumplayer.api.interfaces.render.RenderUtil;
import com.muoniumplayer.api.interfaces.render.ShaderUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ChatComponentText;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class OpenAPIImpl extends OpenAPI {

    private final List<EventHandler> eventHandlers = new CopyOnWriteArrayList<>();
    private final List<ExtensionModule> modules = new CopyOnWriteArrayList<>();
    private final List<ExtensionWidget> widgets = new CopyOnWriteArrayList<>();

    private final GLStateManager glStateManager = new GLStateManagerImpl();
    private final ValueManager valueManager = new ValueManagerImpl();
    private final FontUtil fontUtil = new FontUtilImpl();
    private final ShaderUtil shaderUtil = new ShaderUtilImpl();
    private final RenderUtil renderUtil = new RenderUtilImpl();

    @Override
    public void registerEvent(EventHandler handler) {
        if (!eventHandlers.contains(handler)) {
            eventHandlers.add(handler);
        }
    }

    @Override
    public void unregisterEvent(EventHandler handler) {
        eventHandlers.remove(handler);
    }

    @Override
    public void registerFeature(Object feature) {
        if (feature instanceof ExtensionModule) {
            modules.add((ExtensionModule) feature);
        } else if (feature instanceof ExtensionWidget) {
            widgets.add((ExtensionWidget) feature);
        }
    }

    @Override
    public void displayScreen(ExtensionScreen screen) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null) {
            return;
        }
        boolean leavingMusicUi = screen == null
                && (mc.currentScreen instanceof com.muoniumplayer.core.screens.ncm.NCMScreen
                || mc.currentScreen instanceof com.muoniumplayer.core.screens.ncm.IslandSearchOverlay
                || mc.currentScreen instanceof com.muoniumplayer.core.screens.ncm.MusicCardOverlay);
        mc.displayGuiScreen(screen);
        if (leavingMusicUi && mc.currentScreen == null) {
            com.muoniumplayer.core.utils.IMBlockerCompat.restoreGameIMEState();
        }
    }

    @Override
    public void printMessage(String message) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null && message != null) {
            mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentText(message));
        }
    }

    @Override
    public ValueManager getValueManager() {
        return valueManager;
    }

    @Override
    public GLStateManager getGLStateManager() {
        return glStateManager;
    }

    @Override
    public ShaderUtil getShaderUtil() {
        return shaderUtil;
    }

    @Override
    public FontUtil getFontUtil() {
        return fontUtil;
    }

    @Override
    public RenderUtil getRenderUtil() {
        return renderUtil;
    }

    public List<EventHandler> getEventHandlers() {
        return Collections.unmodifiableList(eventHandlers);
    }

    public List<ExtensionModule> getModules() {
        return Collections.unmodifiableList(modules);
    }

    public List<ExtensionWidget> getWidgets() {
        return Collections.unmodifiableList(widgets);
    }
}
