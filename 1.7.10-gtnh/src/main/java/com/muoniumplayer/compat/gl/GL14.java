package com.muoniumplayer.compat.gl;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

/**
 * {@code org.lwjgl.opengl.GL14} 的替身：常量与方法透传真 LWJGL 3。
 */
@Lwjgl3Aware
public class GL14 extends org.lwjgl.opengl.GL14 {

    protected GL14() {
    }

    public static void glBlendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        org.lwjgl.opengl.GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
    }
}
