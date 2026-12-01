package com.muoniumplayer.compat.gl;

import com.muoniumplayer.render.skija.AngelicaBackendBridge;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

/**
 * {@code org.lwjgl.opengl.GL14} 的替身：OpenGL 模式下透传真 LWJGL 3，SDL_GPU 模式下转交 Angelica GLSM。
 */
@Lwjgl3Aware
public class GL14 extends org.lwjgl.opengl.GL14 {

    protected GL14() {
    }

    public static void glBlendFuncSeparate(int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
        if (AngelicaBackendBridge.isSdlGpu()) {
            AngelicaBackendBridge.blendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
            return;
        }
        org.lwjgl.opengl.GL14.glBlendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha);
    }
}
