package com.muoniumplayer.compat.mc;

import com.muoniumplayer.compat.lwjgl2.Keyboard;
import com.muoniumplayer.compat.lwjgl2.Mouse;
import com.muoniumplayer.core.utils.KeyboardUtils;
import com.muoniumplayer.render.skija.SkijaHost;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 1.7.10 {@code net.minecraft.client.gui.GuiScreen} 的兼容基类。
 *
 * <p>保留与 1.8.9/1.20.1 共享层一致的生命周期与方法签名：
 * <ul>
 *   <li>将 1.7.10 的 {@code mouseMovedOrUp(x, y, state)}（{@code state >= 0}）桥接到 {@link #mouseReleased(int, int, int)}；</li>
 *   <li>在 {@link #handleMouseInput()} 中提前把 LWJGL 滚轮增量推入 {@link Mouse} 累加器，
 *       避免原版事件泵消费掉滚轮后渲染期 {@code Mouse.getDWheel()} 读不到值；</li>
 *   <li>在打开/关闭界面时以反射方式配对调用 lwjgl3ify 3.x（SDL3）的
 *       {@code InputEvents.beginTextInput()/endTextInput()}，使中文 IME 输入法在 GTNH 2.9.0 上原生可用
 *       （GTNH 2.8.x GLFW 后端无此方法，自动静默跳过）；</li>
 *   <li>由事件处理器在 {@code DrawScreenEvent.Pre} 中调用 {@link #renderWithSkija(int, int, float)}，
 *       保证每一帧都在 {@code SkijaHost.beginFrame()/endFrame()} 括号内完成并完整还原 GL 状态。</li>
 * </ul>
 */
@Lwjgl3Aware
public abstract class GuiScreen extends net.minecraft.client.gui.GuiScreen {

    private static volatile boolean textInputApiChecked;
    private static Method beginTextInputMethod;
    private static Method endTextInputMethod;

    protected final FontRenderer fontRendererObj = FontRenderer.vanilla();
    protected final List<GuiButton> buttonList = new ArrayList<>();

    private boolean textInputStarted;

    protected GuiScreen() {
        this.mc = Minecraft.getMinecraft();
    }

    @Override
    public void setWorldAndResolution(Minecraft mc, int width, int height) {
        this.mc = mc;
        this.width = width;
        this.height = height;
        this.buttonList.clear();
        if (!textInputStarted) {
            textInputStarted = true;
            invokeTextInput(true);
        }
        this.initGui();
    }

    @Override
    public void initGui() {
    }

    @Override
    public void onGuiClosed() {
        releaseTextInput();
    }

    /** 供外部事件（例如屏幕被切换掉而子类覆写了 onGuiClosed 未调 super）兜底释放 SDL3 文本输入计数。 */
    public final void releaseTextInput() {
        if (textInputStarted) {
            textInputStarted = false;
            invokeTextInput(false);
        }
    }

    @Override
    public void updateScreen() {
    }

    /**
     * 在 Skija 帧括号内执行本界面的 {@link #drawScreen(int, int, float)}。
     * 由 {@code MuoniumPlayerForge1710} 的 {@code DrawScreenEvent.Pre} 调用。
     */
    public final void renderWithSkija(int mouseX, int mouseY, float partialTicks) {
        boolean skijaFrame = SkijaHost.beginFrame() != null;
        try {
            if (skijaFrame) {
                drawScreen(mouseX, mouseY, partialTicks);
            }
        } finally {
            if (skijaFrame) {
                SkijaHost.endFrame();
            }
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        Minecraft client = this.mc != null ? this.mc : Minecraft.getMinecraft();
        for (GuiButton button : buttonList) {
            button.drawButton(client, mouseX, mouseY);
        }
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            closeScreen();
        }
    }

    public void closeScreen() {
        Minecraft client = this.mc != null ? this.mc : Minecraft.getMinecraft();
        if (client != null) {
            client.displayGuiScreen(null);
        }
    }

    @Override
    public void handleMouseInput() {
        try {
            int wheel = org.lwjglx.input.Mouse.getEventDWheel();
            if (wheel != 0) {
                Mouse.pushRawWheelDelta(wheel);
            }
        } catch (Throwable ignored) {
        }
        super.handleMouseInput();
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) {
        if (mouseButton != 0) {
            return;
        }
        for (GuiButton button : new ArrayList<>(buttonList)) {
            if (button.mousePressed(mouseX, mouseY)) {
                button.playDownSound();
                actionPerformed(button);
                return;
            }
        }
    }

    @Override
    protected void mouseMovedOrUp(int mouseX, int mouseY, int state) {
        super.mouseMovedOrUp(mouseX, mouseY, state);
        if (state >= 0) {
            mouseReleased(mouseX, mouseY, state);
        }
    }

    protected void mouseReleased(int mouseX, int mouseY, int state) {
    }

    protected void actionPerformed(GuiButton button) {
    }

    @Override
    public boolean doesGuiPauseGame() {
        return true;
    }

    public void drawCenteredString(FontRenderer fontRenderer, String text, int x, int y, int color) {
        if (fontRenderer == null || text == null) {
            return;
        }
        fontRenderer.drawStringWithShadow(text, x - fontRenderer.getStringWidth(text) / 2.0F, y, color);
    }

    public static void drawRect(int left, int top, int right, int bottom, int color) {
        Gui.drawRect(left, top, right, bottom, color);
    }

    public static void setClipboardString(String text) {
        KeyboardUtils.setClipboardString(text);
    }

    public static String getClipboardString() {
        return KeyboardUtils.getClipboardString();
    }

    private static void invokeTextInput(boolean begin) {
        if (!textInputApiChecked) {
            textInputApiChecked = true;
            try {
                Class<?> inputEvents = Class.forName("me.eigenraven.lwjgl3ify.api.InputEvents");
                beginTextInputMethod = inputEvents.getMethod("beginTextInput");
                endTextInputMethod = inputEvents.getMethod("endTextInput");
            } catch (Throwable ignored) {
                beginTextInputMethod = null;
                endTextInputMethod = null;
            }
        }
        try {
            Method m = begin ? beginTextInputMethod : endTextInputMethod;
            if (m != null) {
                m.invoke(null);
            }
        } catch (Throwable ignored) {
        }
    }
}
