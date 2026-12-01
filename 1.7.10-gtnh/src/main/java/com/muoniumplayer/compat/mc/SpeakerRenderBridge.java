package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.ncm.music.acoustics.SpeakerState;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

/**
 * 世界声源线框标记渲染桥（GTNH 1.7.10，纯 OpenGL 3.2 Core Profile 管线）。
 *
 * <p>在虚拟音箱锚点处绘制 0.7 格立方体线框 + 底座十字（绿色=活跃，黄色=降级），
 * 不依赖固定管线，完全兼容 GTNH 2.8.x 与 GTNH 2.9.x Core Profile。</p>
 */
@Lwjgl3Aware
public final class SpeakerRenderBridge {

    private static final float HALF = 0.35f;
    private static final float BASE_R = 0.55f;
    // 12 条立方体边 + 2 条底座十字 = 14 条线段 = 28 顶点；每顶点 7 float (x,y,z,r,g,b,a)
    private static final int MAX_VERTS = 28;
    private static final int FLOATS_PER_VERT = 7;

    private static final String VERT_SRC =
            "#version 150\n"
            + "in vec3 aPos;\n"
            + "in vec4 aColor;\n"
            + "uniform mat4 uMvp;\n"
            + "out vec4 vColor;\n"
            + "void main() {\n"
            + "    gl_Position = uMvp * vec4(aPos, 1.0);\n"
            + "    vColor = aColor;\n"
            + "}\n";

    private static final String FRAG_SRC =
            "#version 150\n"
            + "in vec4 vColor;\n"
            + "out vec4 fragColor;\n"
            + "void main() {\n"
            + "    fragColor = vColor;\n"
            + "}\n";

    private static boolean broken;
    private static boolean ready;
    private static int program;
    private static int mvpLoc = -1;
    private static int vao;
    private static int vbo;
    private static final FloatBuffer mvpBuf = MemoryUtil.memAllocFloat(16);
    private static final FloatBuffer vertBuf = MemoryUtil.memAllocFloat(MAX_VERTS * FLOATS_PER_VERT);

    private SpeakerRenderBridge() {
    }

    public static void render(float partialTicks) {
        if (broken || !SpeakerManager.hasSpeaker()) {
            return;
        }
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null || mc.theWorld == null) {
                return;
            }
            SpeakerState s = SpeakerState.get();
            if (s == null || !SpeakerManager.dimensionKey(mc.theWorld).equals(s.dimension())) {
                return;
            }
            CameraAccess cam = CameraAccess.capture(partialTicks);
            if (cam == null || cam.windowWidth() <= 0 || cam.windowHeight() <= 0) {
                return;
            }
            boolean sdlGpu = com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu();
            if (!sdlGpu && !ensureGl()) {
                return;
            }

            float[] proj = new float[16];
            float[] view = new float[16];
            float[] mvp = new float[16];
            WorldLyricsBridge.buildMatrices(mc, cam, proj, view);
            if (!sdlGpu) {
                WorldBillboard.Mat4.mul(proj, view, mvp);
            }

            int rgb = SpeakerManager.currentStatus() == SpeakerState.Status.ACTIVE ? 0x3CE86A : 0xF0C440;
            float r = ((rgb >>> 16) & 0xFF) / 255f;
            float g = ((rgb >>> 8) & 0xFF) / 255f;
            float b = (rgb & 0xFF) / 255f;

            float cx = (float) (s.x() - cam.eyeX());
            float cy = (float) (s.y() - cam.eyeY());
            float cz = (float) (s.z() - cam.eyeZ());

            vertBuf.clear();
            float aBox = 230f / 255f;
            float x0 = cx - HALF, x1 = cx + HALF;
            float y0 = cy - HALF, y1 = cy + HALF;
            float z0 = cz - HALF, z1 = cz + HALF;
            addLine(x0, y0, z0, x1, y0, z0, r, g, b, aBox);
            addLine(x1, y0, z0, x1, y0, z1, r, g, b, aBox);
            addLine(x1, y0, z1, x0, y0, z1, r, g, b, aBox);
            addLine(x0, y0, z1, x0, y0, z0, r, g, b, aBox);
            addLine(x0, y1, z0, x1, y1, z0, r, g, b, aBox);
            addLine(x1, y1, z0, x1, y1, z1, r, g, b, aBox);
            addLine(x1, y1, z1, x0, y1, z1, r, g, b, aBox);
            addLine(x0, y1, z1, x0, y1, z0, r, g, b, aBox);
            addLine(x0, y0, z0, x0, y1, z0, r, g, b, aBox);
            addLine(x1, y0, z0, x1, y1, z0, r, g, b, aBox);
            addLine(x1, y0, z1, x1, y1, z1, r, g, b, aBox);
            addLine(x0, y0, z1, x0, y1, z1, r, g, b, aBox);

            float aBase = 200f / 255f;
            float by = cy - HALF - 0.05f;
            addLine(cx - BASE_R, by, cz, cx + BASE_R, by, cz, r, g, b, aBase);
            addLine(cx, by, cz - BASE_R, cx, by, cz + BASE_R, r, g, b, aBase);
            vertBuf.flip();

            if (sdlGpu) {
                com.muoniumplayer.render.skija.AngelicaBackendBridge.drawWorldLines(proj, view, vertBuf, MAX_VERTS);
                return;
            }

            int prevProg = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            int prevVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            int prevVbo = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
            boolean prevBlend = GL11.glIsEnabled(GL11.GL_BLEND);
            int prevSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
            int prevDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
            int prevSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
            int prevDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
            boolean prevDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            boolean prevDepthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);

            try {
                GL11.glEnable(GL11.GL_BLEND);
                GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
                GL11.glEnable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(false);

                GL20.glUseProgram(program);
                mvpBuf.clear();
                mvpBuf.put(mvp, 0, 16).flip();
                GL20.glUniformMatrix4fv(mvpLoc, false, mvpBuf);

                GL30.glBindVertexArray(vao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
                GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, vertBuf);
                GL11.glDrawArrays(GL11.GL_LINES, 0, MAX_VERTS);
            } finally {
                GL20.glUseProgram(prevProg);
                GL30.glBindVertexArray(prevVao);
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, prevVbo);
                if (prevBlend) GL11.glEnable(GL11.GL_BLEND); else GL11.glDisable(GL11.GL_BLEND);
                GL14.glBlendFuncSeparate(prevSrcRgb, prevDstRgb, prevSrcA, prevDstA);
                if (prevDepth) GL11.glEnable(GL11.GL_DEPTH_TEST); else GL11.glDisable(GL11.GL_DEPTH_TEST);
                GL11.glDepthMask(prevDepthMask);
            }
        } catch (Throwable ignored) {
            broken = true;
        }
    }

    private static void addLine(float ax, float ay, float az, float bx, float by, float bz,
                                float r, float g, float b, float a) {
        vertBuf.put(ax).put(ay).put(az).put(r).put(g).put(b).put(a);
        vertBuf.put(bx).put(by).put(bz).put(r).put(g).put(b).put(a);
    }

    private static boolean ensureGl() {
        if (ready) {
            return true;
        }
        if (!GL.getCapabilities().OpenGL32) {
            broken = true;
            return false;
        }
        int vs = GL20.glCreateShader(GL20.GL_VERTEX_SHADER);
        int fs = GL20.glCreateShader(GL20.GL_FRAGMENT_SHADER);
        try {
            GL20.glShaderSource(vs, VERT_SRC);
            GL20.glCompileShader(vs);
            if (GL20.glGetShaderi(vs, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetShaderInfoLog(vs));
            }
            GL20.glShaderSource(fs, FRAG_SRC);
            GL20.glCompileShader(fs);
            if (GL20.glGetShaderi(fs, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetShaderInfoLog(fs));
            }
            program = GL20.glCreateProgram();
            GL20.glAttachShader(program, vs);
            GL20.glAttachShader(program, fs);
            GL20.glBindAttribLocation(program, 0, "aPos");
            GL20.glBindAttribLocation(program, 1, "aColor");
            GL20.glLinkProgram(program);
            if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                throw new IllegalStateException(GL20.glGetProgramInfoLog(program));
            }
            mvpLoc = GL20.glGetUniformLocation(program, "uMvp");
            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) MAX_VERTS * FLOATS_PER_VERT * Float.BYTES, GL15.GL_STREAM_DRAW);
            int stride = FLOATS_PER_VERT * Float.BYTES;
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 4, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);
            ready = true;
            return true;
        } finally {
            GL20.glDeleteShader(vs);
            GL20.glDeleteShader(fs);
        }
    }
}
