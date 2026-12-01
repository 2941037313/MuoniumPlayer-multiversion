package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.lyrics3d.LyricGlyphAtlas;
import com.muoniumplayer.core.lyrics3d.RowGlowSprite;
import com.muoniumplayer.core.lyrics3d.WorldLyricsRenderer;
import com.muoniumplayer.core.lyrics3d.WorldLyricsSettings;
import com.muoniumplayer.core.lyrics3d.WorldLyricsState;
import com.muoniumplayer.core.rendering.font.TextGlow;
import com.muoniumplayer.render.skija.SkijaTrailRenderer;
import io.github.humbleui.skija.Picture;
import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;
import net.minecraft.client.Minecraft;
import net.minecraft.util.MathHelper;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.util.Arrays;

/**
 * 3D 世界歌词宿主绘制实现（GTNH 1.7.10，纯 OpenGL 3.2 Core Profile 管线）。
 *
 * <p>零固定管线依赖（不调 {@code glBegin}/{@code glMatrixMode}/{@code glGetFloat(GL_PROJECTION_MATRIX)}），
 * 自持 {@code #version 150} 着色器 + VAO + 动态流式 VBO + 列主序 4×4 矩阵栈，
 * 原生兼容 GTNH 2.8.x（Compat Profile / Angelica 1.x）与 GTNH 2.9.x（Core Profile / Angelica 2.x），
 * 并同时支持逐字图集、行光晕、绘光特效、GPU 拖尾画布与 Sonnet 画布。</p>
 */
@Lwjgl3Aware
public final class WorldBillboard implements WorldLyricsRenderer.Host {

    static final boolean TRACE = Boolean.getBoolean("muonium.debug.worldLyrics");

    static final float SHADOW_OFFSET_PX = 0.5f;
    static final float SHADOW_OFFSET_Y_PX = 1.0f;
    static final float SHADOW_STRENGTH = 0.22f;

    public static final WorldBillboard INSTANCE = new WorldBillboard();

    private static final int MAX_STACK = 16;
    private static final int FLOATS_PER_VERTEX = 9; // x, y, z, u, v, r, g, b, a
    private static final int INITIAL_QUAD_CAPACITY = 256;
    // 256 KB 流式环形 VBO（约 1213 个 quad），避免单帧内每批次反复 glBufferData orphan
    private static final int STREAM_RING_FLOATS = 65536;

    private static final String VERT_SRC =
            "#version 150\n"
            + "in vec3 aPos;\n"
            + "in vec2 aUv;\n"
            + "in vec4 aColor;\n"
            + "uniform mat4 uMvp;\n"
            + "out vec2 vUv;\n"
            + "out vec4 vColor;\n"
            + "void main() {\n"
            + "    gl_Position = uMvp * vec4(aPos, 1.0);\n"
            + "    vUv = aUv;\n"
            + "    vColor = aColor;\n"
            + "}\n";

    private static final String FRAG_SRC =
            "#version 150\n"
            + "uniform sampler2D uTex;\n"
            + "in vec2 vUv;\n"
            + "in vec4 vColor;\n"
            + "out vec4 fragColor;\n"
            + "void main() {\n"
            + "    vec4 c = texture(uTex, vUv) * vColor;\n"
            + "    if (c.a <= 0.0005) discard;\n"
            + "    fragColor = c;\n"
            + "}\n";

    // 列主序 4x4 矩阵栈：projMat * modelViewStack[sp] = mvp
    private final float[] projMat = new float[16];
    private final float[][] mvStack = new float[MAX_STACK][16];
    private final float[] mvpMat = new float[16];
    private int stackDepth;
    private boolean active;

    private double camX, camY, camZ;

    // GL 3.2 流式批处理器
    private int program;
    private int mvpLoc = -1;
    private int texLoc = -1;
    private int vao;
    private int vbo;
    private int vboCapacityFloats;
    private int vboWriteOffsetFloats;
    private boolean glReady;
    private boolean glFailed;
    private static boolean samplerCapChecked;
    private static boolean samplerCapAvailable;

    // 帧内 GL 状态缓存（避免同帧多次 flush 重复 glUseProgram/glBindVertexArray/glUniformMatrix4fv）
    private boolean pipelineBound;
    private boolean mvpDirty;
    private boolean lastAdditiveSet;
    private boolean lastAdditive;
    private int lastBoundTex;

    // 当前合批状态（同纹理 + 同混合模式合批，避免不必要的 draw call）
    private int batchTexId;
    private boolean batchAdditive;
    private float[] batchVerts = new float[INITIAL_QUAD_CAPACITY * 6 * FLOATS_PER_VERTEX];
    private int batchFloatCount;
    private FloatBuffer uploadScratch;
    private final FloatBuffer mvpBuf = MemoryUtil.memAllocFloat(16);

    // 3 层延迟字形桶（阴影 → 加色光晕 → 本体）：消除逐字交替混合模式导致的 60+ 次碎片 draw call
    private final QuadBucket shadowBucket = new QuadBucket(false);
    private final QuadBucket glowBucket = new QuadBucket(true);
    private final QuadBucket inkBucket = new QuadBucket(false);

    static final class QuadBucket {
        final boolean additive;
        int texId;
        float[] verts = new float[128 * 6 * FLOATS_PER_VERTEX];
        int floatCount;

        QuadBucket(boolean additive) {
            this.additive = additive;
        }

        boolean isEmpty() {
            return floatCount <= 0;
        }

        void reset() {
            texId = 0;
            floatCount = 0;
        }

        void ensureCapacity(int extraFloats) {
            int needed = floatCount + extraFloats;
            if (needed > verts.length) {
                verts = Arrays.copyOf(verts, Math.max(needed, verts.length * 2));
            }
        }

        void appendQuad(int tex,
                        float x0, float y0, float u0, float v0,
                        float x1, float y1, float u1, float v1,
                        float x2, float y2, float u2, float v2,
                        float x3, float y3, float u3, float v3,
                        int argb) {
            this.texId = tex;
            ensureCapacity(6 * FLOATS_PER_VERTEX);
            float a = ((argb >>> 24) & 0xFF) / 255f;
            float r = ((argb >>> 16) & 0xFF) / 255f;
            float g = ((argb >>> 8) & 0xFF) / 255f;
            float b = (argb & 0xFF) / 255f;
            put(x0, y0, u0, v0, r, g, b, a);
            put(x1, y1, u1, v1, r, g, b, a);
            put(x2, y2, u2, v2, r, g, b, a);
            put(x0, y0, u0, v0, r, g, b, a);
            put(x2, y2, u2, v2, r, g, b, a);
            put(x3, y3, u3, v3, r, g, b, a);
        }

        private void put(float x, float y, float u, float v, float r, float g, float b, float a) {
            int o = floatCount;
            verts[o] = x;
            verts[o + 1] = y;
            verts[o + 2] = 0f;
            verts[o + 3] = u;
            verts[o + 4] = v;
            verts[o + 5] = r;
            verts[o + 6] = g;
            verts[o + 7] = b;
            verts[o + 8] = a;
            floatCount = o + 9;
        }
    }

    // 复用特效纹理与画布槽位
    private static GlTex trailTex;
    private static boolean trailError;
    private static GlTex haloTex;
    private static boolean haloError;
    private static GlTex starTex;
    private static boolean starError;
    private static GlTex streakTex;
    private static boolean streakError;
    private static GlTex ringTex;
    private static boolean ringError;

    // 行级光晕槽位
    private static GlTex rowGlowTex;
    private static String rowGlowKey = "";
    private static boolean rowGlowError;

    // 拖尾/Sonnet 画布槽位（0..3 绘光行，4 Sonnet）
    private static final GlTex[] trailCanvasTex = new GlTex[5];
    private static boolean trailCanvasError;

    private boolean tracedSmooth;
    private boolean tracedPixel;

    private WorldBillboard() {
    }

    /** 帧内开始绘制：设置投影矩阵与相机视角根矩阵。 */
    public boolean begin(float[] projection, float[] baseViewPose, double camX, double camY, double camZ) {
        if (glFailed) {
            return false;
        }
        if (!ensureGl()) {
            return false;
        }
        System.arraycopy(projection, 0, projMat, 0, 16);
        System.arraycopy(baseViewPose, 0, mvStack[0], 0, 16);
        stackDepth = 0;
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        batchTexId = 0;
        batchAdditive = false;
        batchFloatCount = 0;
        shadowBucket.reset();
        glowBucket.reset();
        inkBucket.reset();
        pipelineBound = false;
        mvpDirty = true;
        lastAdditiveSet = false;
        lastBoundTex = 0;
        active = true;
        recomputeMvp();
        if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
            com.muoniumplayer.render.skija.AngelicaBackendBridge.beginWorldLyricsPass(projMat);
        }
        return true;
    }

    /** 帧末收批。 */
    public void end() {
        try {
            flushAll();
        } finally {
            if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
                com.muoniumplayer.render.skija.AngelicaBackendBridge.endWorldLyricsPass();
            }
            active = false;
            pipelineBound = false;
            lastAdditiveSet = false;
            lastBoundTex = 0;
            batchTexId = 0;
            batchFloatCount = 0;
            shadowBucket.reset();
            glowBucket.reset();
            inkBucket.reset();
            stackDepth = 0;
        }
    }

    private boolean ensureGl() {
        if (glReady) {
            return true;
        }
        if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
            if (!com.muoniumplayer.render.skija.AngelicaBackendBridge.ensureGlsm()) {
                glFailed = true;
                return false;
            }
            glReady = true;
            return true;
        }
        try {
            if (!GL.getCapabilities().OpenGL32) {
                glFailed = true;
                return false;
            }
            int vs = compileShader(GL20.GL_VERTEX_SHADER, VERT_SRC);
            int fs = 0;
            try {
                fs = compileShader(GL20.GL_FRAGMENT_SHADER, FRAG_SRC);
                program = GL20.glCreateProgram();
                GL20.glAttachShader(program, vs);
                GL20.glAttachShader(program, fs);
                GL20.glBindAttribLocation(program, 0, "aPos");
                GL20.glBindAttribLocation(program, 1, "aUv");
                GL20.glBindAttribLocation(program, 2, "aColor");
                GL20.glLinkProgram(program);
                if (GL20.glGetProgrami(program, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                    throw new IllegalStateException("WorldBillboard program link failed: "
                            + GL20.glGetProgramInfoLog(program));
                }
                mvpLoc = GL20.glGetUniformLocation(program, "uMvp");
                texLoc = GL20.glGetUniformLocation(program, "uTex");
            } finally {
                GL20.glDeleteShader(vs);
                if (fs != 0) {
                    GL20.glDeleteShader(fs);
                }
            }

            vao = GL30.glGenVertexArrays();
            vbo = GL15.glGenBuffers();
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            vboCapacityFloats = Math.max(STREAM_RING_FLOATS, INITIAL_QUAD_CAPACITY * 6 * FLOATS_PER_VERTEX);
            vboWriteOffsetFloats = 0;
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) vboCapacityFloats * Float.BYTES, GL15.GL_STREAM_DRAW);
            int stride = FLOATS_PER_VERTEX * Float.BYTES;
            GL20.glEnableVertexAttribArray(0);
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, stride, 0L);
            GL20.glEnableVertexAttribArray(1);
            GL20.glVertexAttribPointer(1, 2, GL11.GL_FLOAT, false, stride, 3L * Float.BYTES);
            GL20.glEnableVertexAttribArray(2);
            GL20.glVertexAttribPointer(2, 4, GL11.GL_FLOAT, false, stride, 5L * Float.BYTES);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, 0);
            GL30.glBindVertexArray(0);

            glReady = true;
            return true;
        } catch (Throwable t) {
            glFailed = true;
            WorldLyricsBridge.traceOnce("WorldBillboard GL3.2 管线初始化失败: " + t);
            return false;
        }
    }

    private static int compileShader(int type, String src) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(id);
            GL20.glDeleteShader(id);
            throw new IllegalStateException("Shader compile failed: " + log);
        }
        return id;
    }

    private void recomputeMvp() {
        Mat4.mul(projMat, mvStack[stackDepth], mvpMat);
        mvpDirty = true;
    }

    @Override
    public void pushBillboard(double rx, double ry, double rz,
                              double yawDeg, double pitchDeg, float scale) {
        if (!active || stackDepth + 1 >= MAX_STACK) {
            return;
        }
        flushAll();
        float[] parent = mvStack[stackDepth];
        float[] child = mvStack[++stackDepth];
        System.arraycopy(parent, 0, child, 0, 16);
        Mat4.translate(child, (float) rx, (float) ry, (float) rz);
        Mat4.rotateY(child, (float) -Math.toRadians(yawDeg));
        Mat4.rotateX(child, (float) Math.toRadians(pitchDeg));
        Mat4.scale(child, -scale, -scale, scale);
        recomputeMvp();
    }

    @Override
    public void popBillboard() {
        if (!active || stackDepth <= 0) {
            return;
        }
        flushAll();
        stackDepth--;
        recomputeMvp();
    }

    private void prepareBatch(int texId, boolean additive) {
        if (hasPendingGlyphBuckets()) {
            flushGlyphBuckets();
        }
        if (batchFloatCount > 0 && (batchTexId != texId || batchAdditive != additive)) {
            flushBatch();
        }
        batchTexId = texId;
        batchAdditive = additive;
    }

    private boolean hasPendingGlyphBuckets() {
        return !shadowBucket.isEmpty() || !glowBucket.isEmpty() || !inkBucket.isEmpty();
    }

    private void flushAll() {
        flushBatch();
        flushGlyphBuckets();
    }

    private void flushGlyphBuckets() {
        if (!hasPendingGlyphBuckets()) {
            return;
        }
        if (!shadowBucket.isEmpty()) {
            drawVertices(shadowBucket.texId, false, shadowBucket.verts, shadowBucket.floatCount);
            shadowBucket.reset();
        }
        if (!glowBucket.isEmpty()) {
            drawVertices(glowBucket.texId, true, glowBucket.verts, glowBucket.floatCount);
            glowBucket.reset();
        }
        if (!inkBucket.isEmpty()) {
            drawVertices(inkBucket.texId, false, inkBucket.verts, inkBucket.floatCount);
            inkBucket.reset();
        }
    }

    private void ensureVertCapacity(int extraFloats) {
        int needed = batchFloatCount + extraFloats;
        if (needed > batchVerts.length) {
            int next = Math.max(needed, batchVerts.length * 2);
            batchVerts = Arrays.copyOf(batchVerts, next);
        }
    }

    private void emitQuad(int texId, boolean additive,
                          float x0, float y0, float u0, float v0,
                          float x1, float y1, float u1, float v1,
                          float x2, float y2, float u2, float v2,
                          float x3, float y3, float u3, float v3,
                          int argb) {
        if (!active || texId == 0) {
            return;
        }
        prepareBatch(texId, additive);
        ensureVertCapacity(6 * FLOATS_PER_VERTEX);

        float a = ((argb >>> 24) & 0xFF) / 255f;
        float r = ((argb >>> 16) & 0xFF) / 255f;
        float g = ((argb >>> 8) & 0xFF) / 255f;
        float b = (argb & 0xFF) / 255f;

        // 两个三角形：(0,1,2) + (0,2,3)
        putVert(x0, y0, u0, v0, r, g, b, a);
        putVert(x1, y1, u1, v1, r, g, b, a);
        putVert(x2, y2, u2, v2, r, g, b, a);

        putVert(x0, y0, u0, v0, r, g, b, a);
        putVert(x2, y2, u2, v2, r, g, b, a);
        putVert(x3, y3, u3, v3, r, g, b, a);
    }

    private void putVert(float x, float y, float u, float v, float r, float g, float b, float a) {
        int o = batchFloatCount;
        batchVerts[o] = x;
        batchVerts[o + 1] = y;
        batchVerts[o + 2] = 0f;
        batchVerts[o + 3] = u;
        batchVerts[o + 4] = v;
        batchVerts[o + 5] = r;
        batchVerts[o + 6] = g;
        batchVerts[o + 7] = b;
        batchVerts[o + 8] = a;
        batchFloatCount = o + 9;
    }

    private void flushBatch() {
        if (batchFloatCount <= 0 || batchTexId == 0 || !glReady) {
            batchFloatCount = 0;
            return;
        }
        drawVertices(batchTexId, batchAdditive, batchVerts, batchFloatCount);
        batchFloatCount = 0;
    }

    private void drawVertices(int texId, boolean additive, float[] verts, int floatCount) {
        if (floatCount <= 0 || texId == 0 || !glReady) {
            return;
        }
        // 本帧如有新烘焙上传的字形页，绘制前每页最多重生成一次 mipmap
        LyricGlyphAtlasBridge.flushDirtyMipmaps();
        if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
            com.muoniumplayer.render.skija.AngelicaBackendBridge.drawWorldQuadBucket(
                    projMat, mvStack[stackDepth], texId, additive, verts, floatCount);
            return;
        }
        int vertCount = floatCount / FLOATS_PER_VERTEX;

        if (!pipelineBound) {
            GL20.glUseProgram(program);
            GL20.glUniform1i(texLoc, 0);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if (!samplerCapChecked) {
                samplerCapChecked = true;
                samplerCapAvailable = GL.getCapabilities().OpenGL33 || GL.getCapabilities().GL_ARB_sampler_objects;
            }
            if (samplerCapAvailable) {
                GL33.glBindSampler(0, 0);
            }
            GL11.glEnable(GL11.GL_BLEND);
            GL11.glDisable(GL11.GL_DEPTH_TEST);
            GL11.glDepthMask(false);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL30.glBindVertexArray(vao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            pipelineBound = true;
            lastAdditiveSet = false;
            lastBoundTex = 0;
            mvpDirty = true;
        }

        if (mvpDirty) {
            mvpBuf.clear();
            mvpBuf.put(mvpMat, 0, 16).flip();
            GL20.glUniformMatrix4fv(mvpLoc, false, mvpBuf);
            mvpDirty = false;
        }

        if (lastBoundTex != texId) {
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            lastBoundTex = texId;
        }

        if (!lastAdditiveSet || lastAdditive != additive) {
            if (additive) {
                GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ONE);
            } else {
                GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            }
            lastAdditive = additive;
            lastAdditiveSet = true;
        }

        // 流式环形 VBO 追加写入：仅在环满或超容时 orphan 一次，避免每批次重分配显存
        if (floatCount > vboCapacityFloats) {
            vboCapacityFloats = Math.max(floatCount, vboCapacityFloats * 2);
            vboWriteOffsetFloats = 0;
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) vboCapacityFloats * Float.BYTES, GL15.GL_STREAM_DRAW);
        } else if (vboWriteOffsetFloats + floatCount > vboCapacityFloats) {
            vboWriteOffsetFloats = 0;
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, (long) vboCapacityFloats * Float.BYTES, GL15.GL_STREAM_DRAW);
        }

        if (uploadScratch == null || uploadScratch.capacity() < floatCount) {
            if (uploadScratch != null) {
                MemoryUtil.memFree(uploadScratch);
            }
            uploadScratch = MemoryUtil.memAllocFloat(Math.max(floatCount, INITIAL_QUAD_CAPACITY * 6 * FLOATS_PER_VERTEX));
        }
        uploadScratch.clear();
        uploadScratch.put(verts, 0, floatCount).flip();
        int firstVertex = vboWriteOffsetFloats / FLOATS_PER_VERTEX;
        GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, (long) vboWriteOffsetFloats * Float.BYTES, uploadScratch);
        vboWriteOffsetFloats += floatCount;

        GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVertex, vertCount);
    }

    private void invalidatePipelineCache() {
        pipelineBound = false;
        lastAdditiveSet = false;
        lastBoundTex = 0;
        mvpDirty = true;
    }

    // ==================== 文本与平滑字形 ====================

    @Override
    public void drawPixelText(String text, float x, float y, int argb, boolean shadow) {
        if (!active || text == null || text.isEmpty()) {
            return;
        }
        int alphaByte = (argb >>> 24) & 0xFF;
        if (alphaByte <= 0) {
            return;
        }
        float alpha = alphaByte / 255f;
        int rgb = argb & 0xFFFFFF;
        // Core-Profile 安全：经由字形图集渲染（无光晕、带原版 1px 偏移阴影），全 Unicode/CJK 完整支持
        if (!LyricGlyphAtlas.isFunctional()) {
            return;
        }
        float cursorX = x;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            float adv = pixelCharWidth(c);
            if (c != ' ' && c != '\t') {
                LyricGlyphAtlas.GlyphCell cell = LyricGlyphAtlas.getInkCell(c, rgb);
                if (cell != null && cell.page instanceof LyricGlyphAtlasBridge.PageHandle page && page.texId != 0) {
                    float inv = 1f / cell.scale;
                    float qLeft = cursorX - cell.inkX * inv;
                    float qTop = y - cell.inkY * inv;
                    float qRight = qLeft + cell.w * inv;
                    float qBottom = qTop + cell.h * inv;
                    float pageF = LyricGlyphAtlas.PAGE_SIZE;
                    float halfTexel = 0.5f / pageF;
                    float u0 = cell.x / pageF + halfTexel;
                    float v0 = cell.y / pageF + halfTexel;
                    float u1 = (cell.x + cell.w) / pageF - halfTexel;
                    float v1 = (cell.y + cell.h) / pageF - halfTexel;
                    if (shadow) {
                        int shadowArgb = ((argb & 0xFCFCFC) >> 2) | (argb & 0xFF000000);
                        emitQuad(page.texId, false,
                                qLeft + 1f, qTop + 1f, u0, v0,
                                qLeft + 1f, qBottom + 1f, u0, v1,
                                qRight + 1f, qBottom + 1f, u1, v1,
                                qRight + 1f, qTop + 1f, u1, v0,
                                shadowArgb);
                    }
                    emitQuad(page.texId, false,
                            qLeft, qTop, u0, v0,
                            qLeft, qBottom, u0, v1,
                            qRight, qBottom, u1, v1,
                            qRight, qTop, u1, v0,
                            argb);
                }
            }
            cursorX += adv;
        }
        if (TRACE && !tracedPixel) {
            tracedPixel = true;
            System.out.println("[WorldLyrics/trace] Core-Profile 像素字已发顶点: \"" + text + "\"");
        }
    }

    @Override
    public void drawSmoothGlyph(char c, float x, float y, float sizePx,
                                int rgb, float alpha, float rot, float dx, float dy, float sc,
                                float glowMul, boolean glowOn, int glowColorRgb, int inkRgb) {
        if (!active || alpha <= 0.002f) {
            return;
        }
        WorldLyricsSettings settings = WorldLyricsBridge.currentSettings;
        float glowStrength = settings != null ? settings.glowStrength : 0f;
        float glowSpread = settings != null ? settings.glowSpread : 1f;
        glowStrength *= glowMul;
        boolean glowActive = glowOn && glowStrength > 0.004f;

        LyricGlyphAtlas.GlyphCell cell = LyricGlyphAtlas.getInkCell(c, rgb & 0xFFFFFF);
        if (cell == null || !(cell.page instanceof LyricGlyphAtlasBridge.PageHandle inkPage) || inkPage.texId == 0) {
            return;
        }

        LyricGlyphAtlas.GlyphCell glowCell = glowActive
                ? LyricGlyphAtlas.getGlowCell(c, glowStrength, glowSpread,
                        glowColorRgb & 0xFFFFFF, rgb & 0xFFFFFF,
                        settings != null ? settings.glowTier : TextGlow.GLOW_TIER_DEFAULT)
                : null;
        LyricGlyphAtlasBridge.PageHandle glowPage =
                (glowCell != null && glowCell.page instanceof LyricGlyphAtlasBridge.PageHandle gp && gp.texId != 0)
                        ? gp : null;

        float inv = 1f / cell.scale;
        float qLeft = x - cell.inkX * inv;
        float qTop = y - cell.inkY * inv;
        float qRight = qLeft + cell.w * inv;
        float qBottom = qTop + cell.h * inv;

        float pageF = LyricGlyphAtlas.PAGE_SIZE;
        float halfTexel = 0.5f / pageF;
        float u0 = cell.x / pageF + halfTexel;
        float v0 = cell.y / pageF + halfTexel;
        float u1 = (cell.x + cell.w) / pageF - halfTexel;
        float v1 = (cell.y + cell.h) / pageF - halfTexel;

        float cx = x + (cell.advance * inv) * 0.5f;
        float cy = y + (cell.inkHeight * inv) * 0.5f;
        boolean transformed = rot != 0f || sc != 1f;
        float cos = transformed ? (float) Math.cos(Math.toRadians(rot)) : 1f;
        float sin = transformed ? (float) Math.sin(Math.toRadians(rot)) : 0f;
        float s = transformed ? sc : 1f;

        int alpha255 = Math.max(0, Math.min(255, (int) (alpha * 255f)));
        int argb = (alpha255 << 24) | (rgb & 0xFFFFFF);

        // 之前如有非字形几何（行光晕/轨迹等）先冲出，确保它们始终位于字形阴影下方
        if (batchFloatCount > 0) {
            flushBatch();
        }
        // 跨图集页时按 阴影→光晕→本体 顺序收掉上一页（正常整行落在同一页，0 次中断）
        if ((!shadowBucket.isEmpty() && shadowBucket.texId != inkPage.texId)
                || (!inkBucket.isEmpty() && inkBucket.texId != inkPage.texId)
                || (glowPage != null && !glowBucket.isEmpty() && glowBucket.texId != glowPage.texId)) {
            flushGlyphBuckets();
        }

        // 1. 阴影（最底层，全部字形合批）
        int shadowArgb = ((int) (alpha255 * SHADOW_STRENGTH) & 0xFF) << 24;
        appendTransformedQuad(shadowBucket, inkPage.texId,
                qLeft + SHADOW_OFFSET_PX, qTop + SHADOW_OFFSET_Y_PX,
                qRight + SHADOW_OFFSET_PX, qBottom + SHADOW_OFFSET_Y_PX,
                cx, cy, cos, sin, s, u0, v0, u1, v1, shadowArgb);

        // 2. 加色晕层（中间层，全部字形合批）
        if (glowPage != null) {
            float gInv = 1f / glowCell.scale;
            float gLeft = x - glowCell.inkX * gInv;
            float gTop = y - glowCell.inkY * gInv;
            float gRight = gLeft + glowCell.w * gInv;
            float gBottom = gTop + glowCell.h * gInv;
            float gu0 = glowCell.x / pageF + halfTexel;
            float gv0 = glowCell.y / pageF + halfTexel;
            float gu1 = (glowCell.x + glowCell.w) / pageF - halfTexel;
            float gv1 = (glowCell.y + glowCell.h) / pageF - halfTexel;
            int glowArgb = (alpha255 << 24) | 0xFFFFFF;
            appendTransformedQuad(glowBucket, glowPage.texId,
                    gLeft, gTop, gRight, gBottom,
                    cx, cy, cos, sin, s, gu0, gv0, gu1, gv1, glowArgb);
        }

        // 3. 墨格本体（最顶层，全部字形合批）
        appendTransformedQuad(inkBucket, inkPage.texId,
                qLeft, qTop, qRight, qBottom,
                cx, cy, cos, sin, s, u0, v0, u1, v1, argb);

        if (TRACE && !tracedSmooth) {
            tracedSmooth = true;
            System.out.println("[WorldLyrics/trace] GTNH Core-Profile 现代字形已发: '" + c
                    + "' cell=" + cell.w + "x" + cell.h + (glowPage != null ? " +glow" : ""));
        }
    }

    @Override
    public void drawOutlinedGlyph(char c, float x, float y, float sizePx,
                                  int rgb, float alpha, float rot, float dx, float dy, float sc,
                                  float strokeWidthPx) {
        drawDecorativeGlyph(c, x, y, rgb, alpha, rot, dx, dy, sc, strokeWidthPx, true);
    }

    @Override
    public void drawTintedGlyph(char c, float x, float y, float sizePx,
                                int rgb, float alpha, float rot, float dx, float dy, float sc) {
        drawDecorativeGlyph(c, x, y, rgb, alpha, rot, dx, dy, sc, 0f, false);
    }

    private void drawDecorativeGlyph(char c, float x, float y, int rgb, float alpha,
                                     float rot, float dx, float dy, float sc,
                                     float strokeWidthPx, boolean outline) {
        if (!active || alpha <= 0.002f) {
            return;
        }
        LyricGlyphAtlas.GlyphCell cell = outline
                ? LyricGlyphAtlas.getOutlineCell(c, strokeWidthPx)
                : LyricGlyphAtlas.getTintCell(c);
        if (cell == null || !(cell.page instanceof LyricGlyphAtlasBridge.PageHandle page) || page.texId == 0) {
            return;
        }
        float inv = 1f / cell.scale;
        float left = x - cell.inkX * inv + dx;
        float top = y - cell.inkY * inv + dy;
        float right = left + cell.w * inv;
        float bottom = top + cell.h * inv;
        float cx = x + cell.advance * inv * 0.5f + dx;
        float cy = y + cell.inkHeight * inv * 0.5f + dy;
        boolean transformed = rot != 0f || sc != 1f;
        float cos = transformed ? (float) Math.cos(Math.toRadians(rot)) : 1f;
        float sin = transformed ? (float) Math.sin(Math.toRadians(rot)) : 0f;
        float s = transformed ? sc : 1f;
        float pageF = LyricGlyphAtlas.PAGE_SIZE;
        float halfTexel = 0.5f / pageF;
        int argb = (Math.max(0, Math.min(255, (int) (alpha * 255f))) << 24) | (rgb & 0xFFFFFF);
        emitTransformedQuad(page.texId, false,
                left, top, right, bottom, cx, cy, cos, sin, s,
                cell.x / pageF + halfTexel, cell.y / pageF + halfTexel,
                (cell.x + cell.w) / pageF - halfTexel, (cell.y + cell.h) / pageF - halfTexel,
                argb);
    }

    private static void appendTransformedQuad(QuadBucket bucket, int texId,
                                              float left, float top, float right, float bottom,
                                              float cx, float cy, float cos, float sin, float s,
                                              float u0, float v0, float u1, float v1, int argb) {
        if (cos == 1f && sin == 0f && s == 1f) {
            bucket.appendQuad(texId,
                    left, top, u0, v0,
                    left, bottom, u0, v1,
                    right, bottom, u1, v1,
                    right, top, u1, v0,
                    argb);
            return;
        }
        float x0 = rx(left, top, cx, cy, cos, sin, s);
        float y0 = ry(left, top, cx, cy, cos, sin, s);
        float x1 = rx(left, bottom, cx, cy, cos, sin, s);
        float y1 = ry(left, bottom, cx, cy, cos, sin, s);
        float x2 = rx(right, bottom, cx, cy, cos, sin, s);
        float y2 = ry(right, bottom, cx, cy, cos, sin, s);
        float x3 = rx(right, top, cx, cy, cos, sin, s);
        float y3 = ry(right, top, cx, cy, cos, sin, s);
        bucket.appendQuad(texId,
                x0, y0, u0, v0,
                x1, y1, u0, v1,
                x2, y2, u1, v1,
                x3, y3, u1, v0,
                argb);
    }

    private void emitTransformedQuad(int texId, boolean additive,
                                     float left, float top, float right, float bottom,
                                     float cx, float cy, float cos, float sin, float s,
                                     float u0, float v0, float u1, float v1, int argb) {
        if (cos == 1f && sin == 0f && s == 1f) {
            emitQuad(texId, additive,
                    left, top, u0, v0,
                    left, bottom, u0, v1,
                    right, bottom, u1, v1,
                    right, top, u1, v0,
                    argb);
            return;
        }
        float x0 = rx(left, top, cx, cy, cos, sin, s);
        float y0 = ry(left, top, cx, cy, cos, sin, s);
        float x1 = rx(left, bottom, cx, cy, cos, sin, s);
        float y1 = ry(left, bottom, cx, cy, cos, sin, s);
        float x2 = rx(right, bottom, cx, cy, cos, sin, s);
        float y2 = ry(right, bottom, cx, cy, cos, sin, s);
        float x3 = rx(right, top, cx, cy, cos, sin, s);
        float y3 = ry(right, top, cx, cy, cos, sin, s);
        emitQuad(texId, additive,
                x0, y0, u0, v0,
                x1, y1, u0, v1,
                x2, y2, u1, v1,
                x3, y3, u1, v0,
                argb);
    }

    private static float rx(float px, float py, float cx, float cy, float cos, float sin, float s) {
        return cx + ((px - cx) * cos - (py - cy) * sin) * s;
    }

    private static float ry(float px, float py, float cx, float cy, float cos, float sin, float s) {
        return cy + ((px - cx) * sin + (py - cy) * cos) * s;
    }

    // ==================== 行光晕、拖尾、绘光特效与 Sonnet 画布 ====================

    @Override
    public void drawGlowBackdrop(String text, float widthPx, int glowColor, float alpha) {
        if (!active || rowGlowError || text == null || text.isEmpty() || alpha <= 0.002f) {
            return;
        }
        WorldLyricsSettings settings = WorldLyricsBridge.currentSettings;
        float strength = settings != null ? settings.glowStrength : 0f;
        float spread = settings != null ? settings.glowSpread : 1f;
        String key = text + "|" + Integer.toHexString(glowColor & 0xFFFFFF)
                + "|" + Math.round(strength * 64f) + "|" + Math.round(spread * 16f)
                + "|" + LyricGlyphAtlas.fontGeneration();

        int[] px = RowGlowSprite.bake(text, glowColor, strength, spread);
        if (px == null) {
            return;
        }
        float pad = RowGlowSprite.padPx(strength, spread);
        int w = RowGlowSprite.width();
        int h = RowGlowSprite.height();
        if (w <= 0 || h <= 0 || px.length < w * h) {
            return;
        }
        if (rowGlowTex == null || rowGlowTex.capW < w || rowGlowTex.capH < h) {
            try {
                flushAll();
                if (rowGlowTex != null) {
                    rowGlowTex.delete();
                }
                rowGlowTex = GlTex.allocate(nextPow2(w), nextPow2(h), true);
                rowGlowKey = null;
                invalidatePipelineCache();
            } catch (Throwable t) {
                rowGlowError = true;
                return;
            }
        }
        if (!key.equals(rowGlowKey)) {
            flushAll();
            rowGlowTex.uploadArgbSub(w, h, px);
            rowGlowKey = key;
            invalidatePipelineCache();
        }

        float textW = RowGlowSprite.textWidth();
        float planeW = textW + pad * 2f;
        float planeH = WorldLyricsState.LINE_H + pad * 2f;
        float x0 = -(textW * 0.5f) - pad;
        float y0 = -(planeH * 0.5f);
        int argb = (Math.min(255, (int) (Math.min(1f, alpha) * 255f)) << 24) | 0xFFFFFF;
        float uMax = (float) w / rowGlowTex.capW;
        float vMax = (float) h / rowGlowTex.capH;
        emitQuad(rowGlowTex.id, true,
                x0, y0, 0f, 0f,
                x0, y0 + planeH, 0f, vMax,
                x0 + planeW, y0 + planeH, uMax, vMax,
                x0 + planeW, y0, uMax, 0f,
                argb);
    }

    @Override
    public void drawTrail(float[] xs, float[] ys, int count, int argb, float widthPx) {
        if (!active || count < 2) {
            return;
        }
        GlTex tex = trailTexture();
        if (tex == null || tex.id == 0) {
            return;
        }
        float half = Math.max(0.15f, widthPx * 0.5f);
        int baseAlpha = (argb >>> 24) & 0xFF;
        int rgb = argb & 0xFFFFFF;
        emitTrailStrip(tex.id, xs, ys, count, half, baseAlpha, rgb);
        emitTrailStrip(tex.id, xs, ys, count, half * 3f, (int) (baseAlpha * 0.35f), rgb);
    }

    private void emitTrailStrip(int texId, float[] xs, float[] ys, int count,
                                float hw, int alpha, int rgb) {
        if (alpha <= 0) {
            return;
        }
        int color = (Math.min(255, alpha) << 24) | rgb;
        for (int i = 0; i < count - 1; i++) {
            float x0 = xs[i], y0 = ys[i];
            float x1 = xs[i + 1], y1 = ys[i + 1];
            int p0 = Math.max(0, i - 1), q0 = Math.min(count - 1, i + 1);
            float dx0 = xs[q0] - xs[p0], dy0 = ys[q0] - ys[p0];
            float l0 = (float) Math.sqrt(dx0 * dx0 + dy0 * dy0);
            float n0x = l0 < 1e-4f ? 0f : -dy0 / l0;
            float n0y = l0 < 1e-4f ? 1f : dx0 / l0;
            int p1 = i, q1 = Math.min(count - 1, i + 2);
            float dx1 = xs[q1] - xs[p1], dy1 = ys[q1] - ys[p1];
            float l1 = (float) Math.sqrt(dx1 * dx1 + dy1 * dy1);
            float n1x = l1 < 1e-4f ? 0f : -dy1 / l1;
            float n1y = l1 < 1e-4f ? 1f : dx1 / l1;

            emitQuad(texId, false,
                    x0 + n0x * hw, y0 + n0y * hw, 0.5f, 0.03f,
                    x0 - n0x * hw, y0 - n0y * hw, 0.5f, 0.03f,
                    x1 - n1x * hw, y1 - n1y * hw, 0.5f, 0.03f,
                    x1 + n1x * hw, y1 + n1y * hw, 0.5f, 0.03f,
                    color);
        }
    }

    @Override
    public boolean supportsGpuTrailCanvas() {
        return active && glReady && SkijaTrailRenderer.available();
    }

    @Override
    public boolean supportsSonnetCanvas() {
        return active && glReady && SkijaTrailRenderer.available();
    }

    @Override
    public boolean drawSonnetCanvas(Picture picture, int w, int h,
                                    float x, float y, float width, float height, float alpha) {
        if (picture == null) {
            return false;
        }
        return drawCanvasCommon(null, picture, w, h, x, y, width, height, alpha, SkijaTrailRenderer.SONNET_SLOT);
    }

    @Override
    public boolean drawGpuTrailCanvas(Picture picture, int w, int h,
                                      float planeX, float planeY, float planeW, float planeH,
                                      float alpha, int slot) {
        if (picture == null) {
            return false;
        }
        return drawCanvasCommon(null, picture, w, h, planeX, planeY, planeW, planeH, alpha, slot);
    }

    @Override
    public boolean drawTrailCanvas(int[] px, int w, int h,
                                   float planeX, float planeY, float planeW, float planeH,
                                   float alpha, int slot) {
        return drawCanvasCommon(px, null, w, h, planeX, planeY, planeW, planeH, alpha, slot);
    }

    private boolean drawCanvasCommon(int[] pxAbgr, Picture picture, int w, int h,
                                     float planeX, float planeY, float planeW, float planeH,
                                     float alpha, int slot) {
        boolean gpu = picture != null;
        boolean sonnet = slot == SkijaTrailRenderer.SONNET_SLOT;
        if (!active || (!gpu && trailCanvasError) || w <= 0 || h <= 0 || alpha <= 0.01f
                || slot < 0 || slot >= trailCanvasTex.length) {
            return false;
        }
        if (gpu && picture == null || !gpu && (pxAbgr == null || pxAbgr.length < w * h)) {
            return false;
        }
        flushAll();
        try {
            GlTex tex = trailCanvasTex[slot];
            if (tex == null || tex.capW < w || tex.capH < h) {
                if (tex != null) {
                    tex.delete();
                }
                tex = GlTex.allocate(nextPow2(w), nextPow2(h), !gpu && !sonnet);
                trailCanvasTex[slot] = tex;
            }
            if (gpu) {
                boolean ok = sonnet
                        ? SkijaTrailRenderer.renderSonnet(picture, w, h, tex, tex.id, tex.capW, tex.capH)
                        : SkijaTrailRenderer.render(picture, w, h, tex.id, tex.capW, tex.capH, slot);
                invalidatePipelineCache();
                if (!ok) {
                    return false;
                }
            } else {
                tex.uploadAbgrSub(w, h, pxAbgr);
                invalidatePipelineCache();
            }

            int argb = (Math.min(255, (int) (Math.min(1f, alpha) * 255f)) << 24) | 0xFFFFFF;
            float uMax = (float) w / tex.capW;
            float vMax = (float) h / tex.capH;
            emitQuad(tex.id, false,
                    planeX, planeY, 0f, 0f,
                    planeX, planeY + planeH, 0f, vMax,
                    planeX + planeW, planeY + planeH, uMax, vMax,
                    planeX + planeW, planeY, uMax, 0f,
                    argb);
            flushAll();
            return true;
        } catch (Throwable t) {
            if (gpu) {
                return false;
            }
            trailCanvasError = true;
            WorldLyricsBridge.traceOnce("拖尾画布纹理失败，径迹退回 quad 带: " + t);
            return false;
        }
    }

    @Override
    public void drawHalo(float cx, float cy, float sizePx, int argb) {
        if (!active || (argb >>> 24) == 0) {
            return;
        }
        GlTex tex = haloTexture();
        if (tex == null || tex.id == 0) {
            return;
        }
        float half = Math.max(1f, sizePx * 0.5f);
        emitQuad(tex.id, false,
                cx - half, cy - half, 0f, 0f,
                cx - half, cy + half, 0f, 1f,
                cx + half, cy + half, 1f, 1f,
                cx + half, cy - half, 1f, 0f,
                argb);
    }

    @Override
    public void drawStar(float cx, float cy, float sizePx, float rotDeg, int argb) {
        if (!active || (argb >>> 24) == 0) {
            return;
        }
        GlTex tex = starTexture();
        if (tex == null || tex.id == 0) {
            return;
        }
        float half = Math.max(1f, sizePx * 0.5f);
        float cos = (float) Math.cos(Math.toRadians(rotDeg));
        float sin = (float) Math.sin(Math.toRadians(rotDeg));
        emitQuad(tex.id, false,
                cx + (-half * cos + half * sin), cy + (-half * sin - half * cos), 0f, 0f,
                cx + (-half * cos - half * sin), cy + (-half * sin + half * cos), 0f, 1f,
                cx + (half * cos - half * sin), cy + (half * sin + half * cos), 1f, 1f,
                cx + (half * cos + half * sin), cy + (half * sin - half * cos), 1f, 0f,
                argb);
    }

    @Override
    public void drawBurstLayer(float cx, float cy, float width, float height, float rotDeg, int argb) {
        if (!active || (argb >>> 24) == 0) {
            return;
        }
        GlTex tex = streakTexture();
        if (tex == null || tex.id == 0) {
            return;
        }
        float cos = (float) Math.cos(Math.toRadians(rotDeg));
        float sin = (float) Math.sin(Math.toRadians(rotDeg));
        float hw = Math.max(0.5f, width * 0.5f);
        float hh = Math.max(0.5f, height * 0.5f);
        float axX = cos, axY = sin;
        float nX = -sin, nY = cos;
        emitQuad(tex.id, false,
                cx - axX * hw - nX * hh, cy - axY * hw - nY * hh, 0f, 0f,
                cx - axX * hw + nX * hh, cy - axY * hw + nY * hh, 0f, 1f,
                cx + axX * hw + nX * hh, cy + axY * hw + nY * hh, 1f, 1f,
                cx + axX * hw - nX * hh, cy + axY * hw - nY * hh, 1f, 0f,
                argb);
    }

    @Override
    public void drawRing(float cx, float cy, float sizePx, int argb) {
        if (!active || (argb >>> 24) == 0) {
            return;
        }
        GlTex tex = ringTexture();
        if (tex == null || tex.id == 0) {
            return;
        }
        float half = Math.max(1f, sizePx * 0.5f);
        emitQuad(tex.id, false,
                cx - half, cy - half, 0f, 0f,
                cx - half, cy + half, 0f, 1f,
                cx + half, cy + half, 1f, 1f,
                cx + half, cy - half, 1f, 0f,
                argb);
    }

    public static void prewarmTextures() {
        trailTexture();
        haloTexture();
        starTexture();
        streakTexture();
    }

    @Override
    public float worldLightLevel() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null) {
            return 1f;
        }
        int bx = MathHelper.floor_double(camX);
        int by = Math.max(0, Math.min(255, MathHelper.floor_double(camY)));
        int bz = MathHelper.floor_double(camZ);
        int raw = mc.theWorld.getBlockLightValue(bx, by, bz);
        return Math.max(0f, Math.min(1f, raw / 15f));
    }

    @Override
    public float pixelWidth(String text) {
        Minecraft mc = Minecraft.getMinecraft();
        return (mc == null || mc.fontRenderer == null || text == null) ? 0f : mc.fontRenderer.getStringWidth(text);
    }

    @Override
    public float pixelCharWidth(char c) {
        Minecraft mc = Minecraft.getMinecraft();
        return (mc == null || mc.fontRenderer == null) ? 0f : mc.fontRenderer.getCharWidth(c);
    }

    @Override
    public float smoothCharWidth(char c, float sizePx) {
        float adv = LyricGlyphAtlas.designAdvance(c);
        if (adv > 0f) {
            return adv;
        }
        return pixelCharWidth(c);
    }

    // ==================== 程序化特效纹理（纯 GL 3.2） ====================

    private static GlTex trailTexture() {
        if (trailError) return null;
        if (trailTex == null) {
            try {
                int[] rgba = new int[128 * 8];
                for (int y = 0; y < 8; y++) {
                    int a = Math.max(0, 255 - (255 * y * y) / (7 * 7));
                    int px = (a << 24) | 0xFFFFFF;
                    for (int x = 0; x < 128; x++) {
                        rgba[y * 128 + x] = px;
                    }
                }
                trailTex = GlTex.fromAbgr(128, 8, rgba, true);
            } catch (Throwable t) {
                trailError = true;
                return null;
            }
        }
        return trailTex;
    }

    private static GlTex haloTexture() {
        if (haloError) return null;
        if (haloTex == null) {
            try {
                int[] rgba = new int[128 * 128];
                for (int y = 0; y < 128; y++) {
                    for (int x = 0; x < 128; x++) {
                        float dx = (x + 0.5f) / 64f - 1f;
                        float dy = (y + 0.5f) / 64f - 1f;
                        float r2 = dx * dx + dy * dy;
                        int a = Math.min(255, (int) (255 * ((float) Math.exp(-r2 * 9f) * 0.85f
                                + (float) Math.exp(-r2 * 2.8f) * 0.15f)));
                        rgba[y * 128 + x] = (a << 24) | 0xFFFFFF;
                    }
                }
                haloTex = GlTex.fromAbgr(128, 128, rgba, true);
            } catch (Throwable t) {
                haloError = true;
                return null;
            }
        }
        return haloTex;
    }

    private static GlTex starTexture() {
        if (starError) return null;
        if (starTex == null) {
            try {
                int size = 256;
                int[] rgba = new int[size * size];
                float half = size * 0.5f;
                for (int y = 0; y < size; y++) {
                    for (int x = 0; x < size; x++) {
                        float nx = (x + 0.5f - half) / half;
                        float ny = (y + 0.5f - half) / half;
                        float r2 = nx * nx + ny * ny;
                        float v = (float) Math.exp(-r2 * 22f) + (float) Math.exp(-r2 * 4.5f) * 0.22f;
                        float ax = Math.abs(nx), ay = Math.abs(ny);
                        float rayX = (float) Math.exp(-ax * 4.2f) * (float) Math.exp(-(ny * ny) * (90f + 260f * ax));
                        float rayY = (float) Math.exp(-ay * 4.2f) * (float) Math.exp(-(nx * nx) * (90f + 260f * ay));
                        v += (rayX + rayY) * 0.85f;
                        float d45x = (nx + ny) * 0.7071f;
                        float d45y = (ny - nx) * 0.7071f;
                        float adx = Math.abs(d45x), ady = Math.abs(d45y);
                        float rayD = (float) Math.exp(-adx * 9f) * (float) Math.exp(-(d45y * d45y) * (160f + 380f * adx))
                                + (float) Math.exp(-ady * 9f) * (float) Math.exp(-(d45x * d45x) * (160f + 380f * ady));
                        v += rayD * 0.4f;
                        int a = Math.min(255, (int) (255 * Math.min(1f, v)));
                        rgba[y * size + x] = (a << 24) | 0xFFFFFF;
                    }
                }
                starTex = GlTex.fromAbgr(size, size, rgba, true);
            } catch (Throwable t) {
                starError = true;
                return null;
            }
        }
        return starTex;
    }

    private static GlTex streakTexture() {
        if (streakError) return null;
        if (streakTex == null) {
            try {
                int[] rgba = new int[128 * 32];
                for (int y = 0; y < 32; y++) {
                    for (int x = 0; x < 128; x++) {
                        float u = (x + 0.5f) / 128f * 2f - 1f;
                        float v = (y + 0.5f) / 32f * 2f - 1f;
                        float a = (float) Math.exp(-u * u * 3.2f) * (float) Math.exp(-v * v * 3.5f);
                        rgba[y * 128 + x] = (Math.min(255, (int) (255 * a)) << 24) | 0xFFFFFF;
                    }
                }
                streakTex = GlTex.fromAbgr(128, 32, rgba, true);
            } catch (Throwable t) {
                streakError = true;
                return null;
            }
        }
        return streakTex;
    }

    private static GlTex ringTexture() {
        if (ringError) return null;
        if (ringTex == null) {
            try {
                int[] rgba = new int[128 * 128];
                for (int y = 0; y < 128; y++) {
                    for (int x = 0; x < 128; x++) {
                        float dx = (x + 0.5f) / 64f - 1f;
                        float dy = (y + 0.5f) / 64f - 1f;
                        float r = (float) Math.sqrt(dx * dx + dy * dy);
                        float band = (float) Math.exp(-((r - 0.62f) * (r - 0.62f)) / (2f * 0.05f * 0.05f));
                        rgba[y * 128 + x] = (Math.min(255, (int) (255 * band)) << 24) | 0xFFFFFF;
                    }
                }
                ringTex = GlTex.fromAbgr(128, 128, rgba, true);
            } catch (Throwable t) {
                ringError = true;
                return null;
            }
        }
        return ringTex;
    }

    private static int nextPow2(int v) {
        int p = 1;
        while (p < v) {
            p <<= 1;
        }
        return p;
    }

    /** 轻量 RGBA8 GL 纹理句柄（Core-Profile 安全，自动保护像素解包状态）。 */
    private static final class GlTex {
        int id;
        final int capW;
        final int capH;
        final int mipTop;

        private GlTex(int id, int capW, int capH, int mipTop) {
            this.id = id;
            this.capW = capW;
            this.capH = capH;
            this.mipTop = mipTop;
        }

        static GlTex allocate(int capW, int capH, boolean mip) {
            if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
                int prevTex = com.muoniumplayer.render.skija.AngelicaBackendBridge.getBoundTexture2D();
                ByteBuffer zeros = MemoryUtil.memCalloc(capW * capH * 4);
                try {
                    int id = com.muoniumplayer.render.skija.AngelicaBackendBridge.genTexture();
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.bindTexture2D(id);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texImage2DRgba(capW, capH, zeros);
                    return new GlTex(id, capW, capH, -1);
                } finally {
                    MemoryUtil.memFree(zeros);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.bindTexture2D(prevTex);
                }
            }
            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            ByteBuffer zeros = MemoryUtil.memCalloc(capW * capH * 4);
            try {
                if (prevPbo != 0) GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);

                int id = GL11.glGenTextures();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, capW, capH, 0,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, zeros);
                int top = mip ? LyricGlyphAtlasBridge.setupMipChain(capW, capH) : -1;
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER,
                        top > 0 ? GL11.GL_LINEAR_MIPMAP_LINEAR : GL11.GL_LINEAR);
                if (top <= 0) {
                    GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
                }
                return new GlTex(id, capW, capH, top);
            } finally {
                MemoryUtil.memFree(zeros);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                if (prevPbo != 0) GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            }
        }

        static GlTex fromAbgr(int w, int h, int[] abgr, boolean mip) {
            GlTex t = allocate(w, h, mip);
            t.uploadAbgrSub(w, h, abgr);
            return t;
        }

        void uploadArgbSub(int w, int h, int[] argb) {
            uploadSubInternal(w, h, argb, false);
        }

        void uploadAbgrSub(int w, int h, int[] abgr) {
            uploadSubInternal(w, h, abgr, true);
        }

        private void uploadSubInternal(int w, int h, int[] px, boolean abgr) {
            if (id == 0 || px.length < w * h) return;
            if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
                int prevTex = com.muoniumplayer.render.skija.AngelicaBackendBridge.getBoundTexture2D();
                ByteBuffer buf = MemoryUtil.memAlloc(w * h * 4);
                try {
                    int count = w * h;
                    if (abgr) {
                        for (int i = 0; i < count; i++) {
                            int p = px[i];
                            buf.put((byte) (p & 0xFF));
                            buf.put((byte) ((p >>> 8) & 0xFF));
                            buf.put((byte) ((p >>> 16) & 0xFF));
                            buf.put((byte) ((p >>> 24) & 0xFF));
                        }
                    } else {
                        for (int i = 0; i < count; i++) {
                            int p = px[i];
                            buf.put((byte) ((p >>> 16) & 0xFF));
                            buf.put((byte) ((p >>> 8) & 0xFF));
                            buf.put((byte) (p & 0xFF));
                            buf.put((byte) ((p >>> 24) & 0xFF));
                        }
                    }
                    buf.flip();
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.bindTexture2D(id);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.texSubImage2DRgba(0, 0, w, h, buf);
                } finally {
                    MemoryUtil.memFree(buf);
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.bindTexture2D(prevTex);
                }
                return;
            }
            int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
            int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
            int prevRowLen = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
            int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
            int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
            ByteBuffer buf = MemoryUtil.memAlloc(w * h * 4);
            try {
                int count = w * h;
                if (abgr) {
                    for (int i = 0; i < count; i++) {
                        int p = px[i];
                        buf.put((byte) (p & 0xFF));
                        buf.put((byte) ((p >>> 8) & 0xFF));
                        buf.put((byte) ((p >>> 16) & 0xFF));
                        buf.put((byte) ((p >>> 24) & 0xFF));
                    }
                } else {
                    for (int i = 0; i < count; i++) {
                        int p = px[i];
                        buf.put((byte) ((p >>> 16) & 0xFF));
                        buf.put((byte) ((p >>> 8) & 0xFF));
                        buf.put((byte) (p & 0xFF));
                        buf.put((byte) ((p >>> 24) & 0xFF));
                    }
                }
                buf.flip();
                if (prevPbo != 0) GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, w, h,
                        GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buf);
                if (mipTop > 0) {
                    GL30.glGenerateMipmap(GL11.GL_TEXTURE_2D);
                }
            } finally {
                MemoryUtil.memFree(buf);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRowLen);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                if (prevPbo != 0) GL21.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, prevTex);
            }
        }

        void delete() {
            if (id != 0) {
                if (com.muoniumplayer.render.skija.AngelicaBackendBridge.isSdlGpu()) {
                    com.muoniumplayer.render.skija.AngelicaBackendBridge.deleteTexture(id);
                } else {
                    GL11.glDeleteTextures(id);
                }
                id = 0;
            }
        }
    }

    /** 最小列主序 4×4 浮点矩阵运算（零 JOML 外部依赖，可在单元测试直接验证）。 */
    static final class Mat4 {
        static void identity(float[] m) {
            Arrays.fill(m, 0f);
            m[0] = m[5] = m[10] = m[15] = 1f;
        }

        static void perspective(float[] out, float fovDeg, float aspect, float near, float far) {
            Arrays.fill(out, 0f);
            float f = 1f / (float) Math.tan(Math.toRadians(fovDeg) * 0.5);
            out[0] = f / Math.max(1e-4f, aspect);
            out[5] = f;
            out[10] = (far + near) / (near - far);
            out[11] = -1f;
            out[14] = (2f * far * near) / (near - far);
        }

        static void mul(float[] a, float[] b, float[] dst) {
            for (int c = 0; c < 4; c++) {
                int co = c * 4;
                float b0 = b[co], b1 = b[co + 1], b2 = b[co + 2], b3 = b[co + 3];
                dst[co]     = a[0] * b0 + a[4] * b1 + a[8]  * b2 + a[12] * b3;
                dst[co + 1] = a[1] * b0 + a[5] * b1 + a[9]  * b2 + a[13] * b3;
                dst[co + 2] = a[2] * b0 + a[6] * b1 + a[10] * b2 + a[14] * b3;
                dst[co + 3] = a[3] * b0 + a[7] * b1 + a[11] * b2 + a[15] * b3;
            }
        }

        static void translate(float[] m, float x, float y, float z) {
            m[12] += m[0] * x + m[4] * y + m[8]  * z;
            m[13] += m[1] * x + m[5] * y + m[9]  * z;
            m[14] += m[2] * x + m[6] * y + m[10] * z;
            m[15] += m[3] * x + m[7] * y + m[11] * z;
        }

        static void scale(float[] m, float sx, float sy, float sz) {
            for (int r = 0; r < 4; r++) {
                m[r]     *= sx;
                m[4 + r] *= sy;
                m[8 + r] *= sz;
            }
        }

        static void rotateX(float[] m, float rad) {
            float c = (float) Math.cos(rad);
            float s = (float) Math.sin(rad);
            for (int r = 0; r < 4; r++) {
                float m1 = m[4 + r];
                float m2 = m[8 + r];
                m[4 + r] = m1 * c + m2 * s;
                m[8 + r] = -m1 * s + m2 * c;
            }
        }

        static void rotateY(float[] m, float rad) {
            float c = (float) Math.cos(rad);
            float s = (float) Math.sin(rad);
            for (int r = 0; r < 4; r++) {
                float m0 = m[r];
                float m2 = m[8 + r];
                m[r]     = m0 * c - m2 * s;
                m[8 + r] = m0 * s + m2 * c;
            }
        }

        static void rotateZ(float[] m, float rad) {
            float c = (float) Math.cos(rad);
            float s = (float) Math.sin(rad);
            for (int r = 0; r < 4; r++) {
                float m0 = m[r];
                float m1 = m[4 + r];
                m[r]     = m0 * c + m1 * s;
                m[4 + r] = -m0 * s + m1 * c;
            }
        }
    }
}
