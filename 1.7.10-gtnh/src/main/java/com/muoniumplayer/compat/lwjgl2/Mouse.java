package com.muoniumplayer.compat.lwjgl2;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

/**
 * LWJGL 2 {@code Mouse} 的 GTNH 兼容桥。
 *
 * <p>{@code org.lwjglx.input.Mouse} 在 lwjgl3ify 2.x 与 3.x 中均保持 LWJGL 2 语义
 * （左下角原点、framebuffer 像素坐标、120/格滚轮）。这里额外维护一层滚轮累加器，
 * 避免 {@code GuiScreen#handleMouseInput()} 先消费掉事件队列后，render 阶段的
 * {@code Mouse.getDWheel()} 读不到滚轮增量。</p>
 */
@Lwjgl3Aware
public final class Mouse {

    private static final int WHEEL_UNIT_PER_NOTCH = 120;
    private static final Object LOCK = new Object();
    private static int accumulatedWheel;

    private Mouse() {
    }

    public static boolean isButtonDown(int button) {
        if (button < 0) {
            return false;
        }
        try {
            return org.lwjglx.input.Mouse.isCreated() && org.lwjglx.input.Mouse.isButtonDown(button);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static int getX() {
        try {
            return org.lwjglx.input.Mouse.isCreated() ? org.lwjglx.input.Mouse.getX() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    public static int getY() {
        try {
            return org.lwjglx.input.Mouse.isCreated() ? org.lwjglx.input.Mouse.getY() : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 读一次即清零，合并事件期捕获的滚轮增量与 lwjglx 原生累加值。 */
    public static int getDWheel() {
        int nativeDelta = 0;
        try {
            if (org.lwjglx.input.Mouse.isCreated()) {
                nativeDelta = org.lwjglx.input.Mouse.getDWheel();
            }
        } catch (Throwable ignored) {
        }
        synchronized (LOCK) {
            int value = accumulatedWheel + nativeDelta;
            accumulatedWheel = 0;
            return value;
        }
    }

    /** 供 GuiScreen#handleMouseInput 将本帧事件中的原始 LWJGL2 滚轮量注入累加器。 */
    public static void pushRawWheelDelta(int rawDelta) {
        if (rawDelta == 0) return;
        synchronized (LOCK) {
            accumulatedWheel += rawDelta;
        }
    }

    /** 供外部按格数（1.0 = 120）投递滚轮量。 */
    public static void pushScrollNotches(double notches) {
        if (notches == 0.0) return;
        synchronized (LOCK) {
            accumulatedWheel += (int) Math.round(notches * WHEEL_UNIT_PER_NOTCH);
        }
    }

    public static void pushScreenScrollNotches(double notches) {
        pushScrollNotches(notches);
    }
}
