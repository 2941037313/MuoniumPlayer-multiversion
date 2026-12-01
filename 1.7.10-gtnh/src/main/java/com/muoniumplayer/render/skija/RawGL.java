package com.muoniumplayer.render.skija;

import me.eigenraven.lwjgl3ify.api.Lwjgl3Aware;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;

/**
 * 绕过 Angelica {@code GLSMRedirector} / {@code AngelicaRedirector} 的裸 LWJGL 3 OpenGL 桥。
 *
 * <h2>为什么必须存在</h2>
 * Angelica 1.x 与 2.x 会在类加载期把任何类字节码中对 {@code org/lwjgl/opengl/GL*} 的静态调用
 * 重定向到 {@code com.gtnewhorizons.angelica.glsm.GLStateManager}。{@code GLStateManager} 维护了
 * 一份软件状态缓存，对「缓存值等于目标值」的调用直接跳过真实 OpenGL 下发；在 Core Profile 下，
 * {@code GLStateManager.glGetInteger(GL_CURRENT_PROGRAM)} 还会返回逻辑值 {@code 0} 而非 FFP 模拟
 * 实际绑定的着色器程序 ID。
 *
 * <p>而 Skia（libskija）在原生 C++ 层直连驱动 OpenGL，会绕开 {@code GLStateManager} 改写 FBO、
 * 着色器程序、VAO、UBO、纹理单元、采样器、裁剪/混合/模板/颜色掩码等几乎全部管线状态。若
 * {@code SkijaHost}、{@code GlassBackdrop} 或 {@code SkijaTrailRenderer} 的保存与还原也经由
 * {@code GLSMRedirector} 落到 {@code GLStateManager}，还原调用会被当成「缓存命中」静默跳过，
 * 导致后续 Minecraft/Angelica 的 {@code Framebuffer.framebufferRender} 在 Skia 的 VAO/着色器下
 * 无法绘制——表现为重启载入 Skia 后立刻全黑屏。</p>
 *
 * <h2>不变量</h2>
 * 本类常量池中<b>不出现任何</b> {@code org/lwjgl/opengl/GL*} 类名（运行期通过拼接类名与
 * {@link MethodHandle} 一次性绑定并由 C2 内联），确保 Angelica 1.x / 2.x 的字节码重定向器完全
 * 跳过本类。{@code SkijaHost} 通过本类读取并还原<b>真实驱动状态</b>，帧结束时驱动状态与
 * {@code GLStateManager}/{@code ShaderManager}/{@code VAOManager} 缓存逐位对齐。
 */
@Lwjgl3Aware
public final class RawGL {

    private static final String GL_PKG = String.join(".", "org", "lwjgl", "opengl") + ".";

    // ---- OpenGL constants (inlined primitives; zero GL class references in bytecode) ----
    public static final int GL_FALSE = 0;
    public static final int GL_TRUE = 1;
    public static final int GL_NO_ERROR = 0;
    public static final int GL_NONE = 0;
    public static final int GL_BACK = 0x0405;
    public static final int GL_FRONT = 0x0404;
    public static final int GL_FRONT_AND_BACK = 0x0408;
    public static final int GL_FILL = 0x1B02;
    public static final int GL_COLOR_BUFFER_BIT = 0x4000;
    public static final int GL_TRIANGLES = 0x0004;

    public static final int GL_VENDOR = 0x1F00;
    public static final int GL_RENDERER = 0x1F01;
    public static final int GL_VERSION = 0x1F02;

    public static final int GL_TEXTURE_2D = 0x0DE1;
    public static final int GL_TEXTURE_BINDING_2D = 0x8069;
    public static final int GL_TEXTURE_MIN_FILTER = 0x2801;
    public static final int GL_TEXTURE_MAG_FILTER = 0x2800;
    public static final int GL_TEXTURE_WRAP_S = 0x2802;
    public static final int GL_TEXTURE_WRAP_T = 0x2803;
    public static final int GL_LINEAR = 0x2601;
    public static final int GL_CLAMP_TO_EDGE = 0x812F;
    public static final int GL_RGBA = 0x1908;
    public static final int GL_RGBA8 = 0x8058;
    public static final int GL_UNSIGNED_BYTE = 0x1401;

    public static final int GL_TEXTURE0 = 0x84C0;
    public static final int GL_ACTIVE_TEXTURE = 0x84E0;
    public static final int GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS = 0x8B4D;

    public static final int GL_VIEWPORT = 0x0BA2;
    public static final int GL_SCISSOR_TEST = 0x0C11;
    public static final int GL_SCISSOR_BOX = 0x0C10;

    public static final int GL_BLEND = 0x0BE2;
    public static final int GL_BLEND_SRC_RGB = 0x80C9;
    public static final int GL_BLEND_DST_RGB = 0x80C8;
    public static final int GL_BLEND_SRC_ALPHA = 0x80CB;
    public static final int GL_BLEND_DST_ALPHA = 0x80CA;
    public static final int GL_BLEND_EQUATION_RGB = 0x8009;
    public static final int GL_BLEND_EQUATION_ALPHA = 0x883D;
    public static final int GL_BLEND_COLOR = 0x8005;
    public static final int GL_CONSTANT_COLOR = 0x8001;
    public static final int GL_ONE_MINUS_CONSTANT_COLOR = 0x8002;
    public static final int GL_CONSTANT_ALPHA = 0x8003;
    public static final int GL_ONE_MINUS_CONSTANT_ALPHA = 0x8004;

    public static final int GL_DEPTH_TEST = 0x0B71;
    public static final int GL_DEPTH_WRITEMASK = 0x0B72;
    public static final int GL_DEPTH_FUNC = 0x0B74;
    public static final int GL_DEPTH_RANGE = 0x0B70;

    public static final int GL_CULL_FACE = 0x0B44;
    public static final int GL_CULL_FACE_MODE = 0x0B45;
    public static final int GL_FRONT_FACE = 0x0B46;

    public static final int GL_ALWAYS = 0x0207;
    public static final int GL_KEEP = 0x1E00;
    public static final int GL_STENCIL_TEST = 0x0B90;
    public static final int GL_STENCIL_WRITEMASK = 0x0B98;
    public static final int GL_STENCIL_FUNC = 0x0B92;
    public static final int GL_STENCIL_REF = 0x0B97;
    public static final int GL_STENCIL_VALUE_MASK = 0x0B93;
    public static final int GL_STENCIL_FAIL = 0x0B94;
    public static final int GL_STENCIL_PASS_DEPTH_FAIL = 0x0B95;
    public static final int GL_STENCIL_PASS_DEPTH_PASS = 0x0B96;
    public static final int GL_STENCIL_BACK_FUNC = 0x8800;
    public static final int GL_STENCIL_BACK_FAIL = 0x8801;
    public static final int GL_STENCIL_BACK_PASS_DEPTH_FAIL = 0x8802;
    public static final int GL_STENCIL_BACK_PASS_DEPTH_PASS = 0x8803;
    public static final int GL_STENCIL_BACK_REF = 0x8CA3;
    public static final int GL_STENCIL_BACK_VALUE_MASK = 0x8CA4;
    public static final int GL_STENCIL_BACK_WRITEMASK = 0x8CA5;

    public static final int GL_COLOR_WRITEMASK = 0x0C23;
    public static final int GL_COLOR_CLEAR_VALUE = 0x0C22;
    public static final int GL_DRAW_BUFFER = 0x0C01;
    public static final int GL_READ_BUFFER = 0x0C02;
    public static final int GL_MAX_DRAW_BUFFERS = 0x8824;
    public static final int GL_DRAW_BUFFER0 = 0x8825;

    public static final int GL_POLYGON_OFFSET_FILL = 0x8037;
    public static final int GL_POLYGON_OFFSET_FACTOR = 0x8038;
    public static final int GL_POLYGON_OFFSET_UNITS = 0x2A00;
    public static final int GL_POLYGON_MODE = 0x0B40;

    public static final int GL_COLOR_LOGIC_OP = 0x0BF2;
    public static final int GL_LOGIC_OP_MODE = 0x0BF0;
    public static final int GL_DITHER = 0x0BD0;
    public static final int GL_MULTISAMPLE = 0x809D;
    public static final int GL_SAMPLES = 0x80A9;
    public static final int GL_SAMPLE_ALPHA_TO_COVERAGE = 0x809E;
    public static final int GL_PROGRAM_POINT_SIZE = 0x8642;
    public static final int GL_RASTERIZER_DISCARD = 0x8C89;
    public static final int GL_FRAMEBUFFER_SRGB = 0x8DB9;
    public static final int GL_PRIMITIVE_RESTART = 0x8F9D;

    public static final int GL_ALPHA_TEST = 0x0BC0;
    public static final int GL_ALPHA_TEST_FUNC = 0x0BC1;
    public static final int GL_ALPHA_TEST_REF = 0x0BC2;

    public static final int GL_UNPACK_ROW_LENGTH = 0x0CF2;
    public static final int GL_UNPACK_SKIP_ROWS = 0x0CF3;
    public static final int GL_UNPACK_SKIP_PIXELS = 0x0CF4;
    public static final int GL_UNPACK_ALIGNMENT = 0x0CF5;
    public static final int GL_PACK_ROW_LENGTH = 0x0D02;
    public static final int GL_PACK_ALIGNMENT = 0x0D05;

    public static final int GL_CURRENT_PROGRAM = 0x8B8D;
    public static final int GL_ARRAY_BUFFER = 0x8892;
    public static final int GL_ELEMENT_ARRAY_BUFFER = 0x8893;
    public static final int GL_ARRAY_BUFFER_BINDING = 0x8894;
    public static final int GL_ELEMENT_ARRAY_BUFFER_BINDING = 0x8895;
    public static final int GL_PIXEL_PACK_BUFFER = 0x88EB;
    public static final int GL_PIXEL_UNPACK_BUFFER = 0x88EC;
    public static final int GL_PIXEL_PACK_BUFFER_BINDING = 0x88ED;
    public static final int GL_PIXEL_UNPACK_BUFFER_BINDING = 0x88EF;

    public static final int GL_UNIFORM_BUFFER = 0x8A11;
    public static final int GL_UNIFORM_BUFFER_BINDING = 0x8A28;
    public static final int GL_UNIFORM_BUFFER_START = 0x8A29;
    public static final int GL_UNIFORM_BUFFER_SIZE = 0x8A2A;
    public static final int GL_MAX_UNIFORM_BUFFER_BINDINGS = 0x8A2F;

    public static final int GL_FRAMEBUFFER = 0x8D40;
    public static final int GL_READ_FRAMEBUFFER = 0x8CA8;
    public static final int GL_DRAW_FRAMEBUFFER = 0x8CA9;
    public static final int GL_DRAW_FRAMEBUFFER_BINDING = 0x8CA6;
    public static final int GL_READ_FRAMEBUFFER_BINDING = 0x8CAA;
    public static final int GL_RENDERBUFFER = 0x8D41;
    public static final int GL_RENDERBUFFER_BINDING = 0x8CA7;
    public static final int GL_COLOR_ATTACHMENT0 = 0x8CE0;
    public static final int GL_DEPTH_STENCIL_ATTACHMENT = 0x821A;
    public static final int GL_DEPTH24_STENCIL8 = 0x88F0;
    public static final int GL_FRAMEBUFFER_COMPLETE = 0x8CD5;
    public static final int GL_VERTEX_ARRAY_BINDING = 0x85B5;
    public static final int GL_SAMPLER_BINDING = 0x8919;

    public static final int GL_CONTEXT_PROFILE_MASK = 0x9126;
    public static final int GL_CONTEXT_CORE_PROFILE_BIT = 0x00000001;

    // ---- Resolved direct LWJGL 3 MethodHandles (C2-inlined static final fields) ----
    private static final MethodHandle MH_GET_CAPABILITIES;

    private static final MethodHandle MH_GL_GET_ERROR;
    private static final MethodHandle MH_GL_GET_STRING;
    private static final MethodHandle MH_GL_GET_BOOLEAN;
    private static final MethodHandle MH_GL_GET_INTEGER;
    private static final MethodHandle MH_GL_GET_INTEGERV_ARR;
    private static final MethodHandle MH_GL_GET_FLOAT;
    private static final MethodHandle MH_GL_GET_FLOATV_ARR;
    private static final MethodHandle MH_GL_IS_ENABLED;
    private static final MethodHandle MH_GL_ENABLE;
    private static final MethodHandle MH_GL_DISABLE;
    private static final MethodHandle MH_GL_VIEWPORT;
    private static final MethodHandle MH_GL_SCISSOR;
    private static final MethodHandle MH_GL_COLOR_MASK;
    private static final MethodHandle MH_GL_DEPTH_MASK;
    private static final MethodHandle MH_GL_DEPTH_FUNC;
    private static final MethodHandle MH_GL_DEPTH_RANGE;
    private static final MethodHandle MH_GL_CULL_FACE;
    private static final MethodHandle MH_GL_FRONT_FACE;
    private static final MethodHandle MH_GL_POLYGON_OFFSET;
    private static final MethodHandle MH_GL_POLYGON_MODE;
    private static final MethodHandle MH_GL_LOGIC_OP;
    private static final MethodHandle MH_GL_ALPHA_FUNC;
    private static final MethodHandle MH_GL_PIXEL_STOREI;
    private static final MethodHandle MH_GL_CLEAR_COLOR;
    private static final MethodHandle MH_GL_CLEAR;
    private static final MethodHandle MH_GL_DRAW_BUFFER;
    private static final MethodHandle MH_GL_READ_BUFFER;
    private static final MethodHandle MH_GL_DRAW_ARRAYS;
    private static final MethodHandle MH_GL_GEN_TEXTURES;
    private static final MethodHandle MH_GL_DELETE_TEXTURES;
    private static final MethodHandle MH_GL_BIND_TEXTURE;
    private static final MethodHandle MH_GL_TEX_PARAMETERI;
    private static final MethodHandle MH_GL_TEX_IMAGE_2D;

    private static final MethodHandle MH_GL_ACTIVE_TEXTURE;

    private static final MethodHandle MH_GL_BLEND_FUNC_SEPARATE;
    private static final MethodHandle MH_GL_BLEND_COLOR;

    private static final MethodHandle MH_GL_BIND_BUFFER;

    private static final MethodHandle MH_GL_USE_PROGRAM;
    private static final MethodHandle MH_GL_BLEND_EQUATION_SEPARATE;
    private static final MethodHandle MH_GL_STENCIL_FUNC_SEPARATE;
    private static final MethodHandle MH_GL_STENCIL_OP_SEPARATE;
    private static final MethodHandle MH_GL_STENCIL_MASK_SEPARATE;
    private static final MethodHandle MH_GL_DRAW_BUFFERS_ARR;
    private static final MethodHandle MH_GL_CREATE_PROGRAM;
    private static final MethodHandle MH_GL_DELETE_PROGRAM;
    private static final MethodHandle MH_GL_CREATE_SHADER;
    private static final MethodHandle MH_GL_DELETE_SHADER;
    private static final MethodHandle MH_GL_ATTACH_SHADER;
    private static final MethodHandle MH_GL_SHADER_SOURCE;
    private static final MethodHandle MH_GL_COMPILE_SHADER;
    private static final MethodHandle MH_GL_LINK_PROGRAM;
    private static final MethodHandle MH_GL_GET_SHADERI;
    private static final MethodHandle MH_GL_GET_SHADER_INFO_LOG;
    private static final MethodHandle MH_GL_GET_PROGRAMI;
    private static final MethodHandle MH_GL_GET_PROGRAM_INFO_LOG;
    private static final MethodHandle MH_GL_GET_UNIFORM_LOCATION;
    private static final MethodHandle MH_GL_UNIFORM_1I;

    private static final MethodHandle MH_GL_GEN_FRAMEBUFFERS;
    private static final MethodHandle MH_GL_DELETE_FRAMEBUFFERS;
    private static final MethodHandle MH_GL_BIND_FRAMEBUFFER;
    private static final MethodHandle MH_GL_FRAMEBUFFER_TEXTURE_2D;
    private static final MethodHandle MH_GL_FRAMEBUFFER_RENDERBUFFER;
    private static final MethodHandle MH_GL_CHECK_FRAMEBUFFER_STATUS;
    private static final MethodHandle MH_GL_BLIT_FRAMEBUFFER;
    private static final MethodHandle MH_GL_GEN_RENDERBUFFERS;
    private static final MethodHandle MH_GL_DELETE_RENDERBUFFERS;
    private static final MethodHandle MH_GL_BIND_RENDERBUFFER;
    private static final MethodHandle MH_GL_RENDERBUFFER_STORAGE;
    private static final MethodHandle MH_GL_GEN_VERTEX_ARRAYS;
    private static final MethodHandle MH_GL_DELETE_VERTEX_ARRAYS;
    private static final MethodHandle MH_GL_BIND_VERTEX_ARRAY;
    private static final MethodHandle MH_GL_COLOR_MASKI;
    private static final MethodHandle MH_GL_GET_INTEGERI;
    private static final MethodHandle MH_GL_GET_INTEGERI_V_ARR;
    private static final MethodHandle MH_GL_BIND_BUFFER_BASE;
    private static final MethodHandle MH_GL_BIND_BUFFER_RANGE;

    private static final MethodHandle MH_GL_GET_INTEGER64I;

    private static final MethodHandle MH_GL_BIND_SAMPLER;

    static {
        MethodHandles.Lookup lookup = MethodHandles.publicLookup();
        Class<?> cGL = loadGlClass("GL");
        Class<?> cCaps = loadGlClass("GLCapabilities");
        Class<?> c11 = loadGlClass("GL11");
        Class<?> c13 = loadGlClass("GL13");
        Class<?> c14 = loadGlClass("GL14");
        Class<?> c15 = loadGlClass("GL15");
        Class<?> c20 = loadGlClass("GL20");
        Class<?> c30 = loadGlClass("GL30");
        Class<?> c32 = loadGlClass("GL32");
        Class<?> c33 = loadGlClass("GL33");

        MH_GET_CAPABILITIES = (cGL != null && cCaps != null)
                ? find(lookup, cGL, "getCapabilities", MethodType.methodType(cCaps))
                : null;

        MH_GL_GET_ERROR = find(lookup, c11, "glGetError", MethodType.methodType(int.class));
        MH_GL_GET_STRING = find(lookup, c11, "glGetString", MethodType.methodType(String.class, int.class));
        MH_GL_GET_BOOLEAN = find(lookup, c11, "glGetBoolean", MethodType.methodType(boolean.class, int.class));
        MH_GL_GET_INTEGER = find(lookup, c11, "glGetInteger", MethodType.methodType(int.class, int.class));
        MH_GL_GET_INTEGERV_ARR = find(lookup, c11, "glGetIntegerv", MethodType.methodType(void.class, int.class, int[].class));
        MH_GL_GET_FLOAT = find(lookup, c11, "glGetFloat", MethodType.methodType(float.class, int.class));
        MH_GL_GET_FLOATV_ARR = find(lookup, c11, "glGetFloatv", MethodType.methodType(void.class, int.class, float[].class));
        MH_GL_IS_ENABLED = find(lookup, c11, "glIsEnabled", MethodType.methodType(boolean.class, int.class));
        MH_GL_ENABLE = find(lookup, c11, "glEnable", MethodType.methodType(void.class, int.class));
        MH_GL_DISABLE = find(lookup, c11, "glDisable", MethodType.methodType(void.class, int.class));
        MH_GL_VIEWPORT = find(lookup, c11, "glViewport", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_SCISSOR = find(lookup, c11, "glScissor", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_COLOR_MASK = find(lookup, c11, "glColorMask", MethodType.methodType(void.class, boolean.class, boolean.class, boolean.class, boolean.class));
        MH_GL_DEPTH_MASK = find(lookup, c11, "glDepthMask", MethodType.methodType(void.class, boolean.class));
        MH_GL_DEPTH_FUNC = find(lookup, c11, "glDepthFunc", MethodType.methodType(void.class, int.class));
        MH_GL_DEPTH_RANGE = find(lookup, c11, "glDepthRange", MethodType.methodType(void.class, double.class, double.class));
        MH_GL_CULL_FACE = find(lookup, c11, "glCullFace", MethodType.methodType(void.class, int.class));
        MH_GL_FRONT_FACE = find(lookup, c11, "glFrontFace", MethodType.methodType(void.class, int.class));
        MH_GL_POLYGON_OFFSET = find(lookup, c11, "glPolygonOffset", MethodType.methodType(void.class, float.class, float.class));
        MH_GL_POLYGON_MODE = find(lookup, c11, "glPolygonMode", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_LOGIC_OP = find(lookup, c11, "glLogicOp", MethodType.methodType(void.class, int.class));
        MH_GL_ALPHA_FUNC = find(lookup, c11, "glAlphaFunc", MethodType.methodType(void.class, int.class, float.class));
        MH_GL_PIXEL_STOREI = find(lookup, c11, "glPixelStorei", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_CLEAR_COLOR = find(lookup, c11, "glClearColor", MethodType.methodType(void.class, float.class, float.class, float.class, float.class));
        MH_GL_CLEAR = find(lookup, c11, "glClear", MethodType.methodType(void.class, int.class));
        MH_GL_DRAW_BUFFER = find(lookup, c11, "glDrawBuffer", MethodType.methodType(void.class, int.class));
        MH_GL_READ_BUFFER = find(lookup, c11, "glReadBuffer", MethodType.methodType(void.class, int.class));
        MH_GL_DRAW_ARRAYS = find(lookup, c11, "glDrawArrays", MethodType.methodType(void.class, int.class, int.class, int.class));
        MH_GL_GEN_TEXTURES = find(lookup, c11, "glGenTextures", MethodType.methodType(int.class));
        MH_GL_DELETE_TEXTURES = find(lookup, c11, "glDeleteTextures", MethodType.methodType(void.class, int.class));
        MH_GL_BIND_TEXTURE = find(lookup, c11, "glBindTexture", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_TEX_PARAMETERI = find(lookup, c11, "glTexParameteri", MethodType.methodType(void.class, int.class, int.class, int.class));
        MH_GL_TEX_IMAGE_2D = find(lookup, c11, "glTexImage2D", MethodType.methodType(
                void.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, ByteBuffer.class));

        MH_GL_ACTIVE_TEXTURE = find(lookup, c13, "glActiveTexture", MethodType.methodType(void.class, int.class));

        MH_GL_BLEND_FUNC_SEPARATE = find(lookup, c14, "glBlendFuncSeparate", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_BLEND_COLOR = find(lookup, c14, "glBlendColor", MethodType.methodType(void.class, float.class, float.class, float.class, float.class));

        MH_GL_BIND_BUFFER = find(lookup, c15, "glBindBuffer", MethodType.methodType(void.class, int.class, int.class));

        MH_GL_USE_PROGRAM = find(lookup, c20, "glUseProgram", MethodType.methodType(void.class, int.class));
        MH_GL_BLEND_EQUATION_SEPARATE = find(lookup, c20, "glBlendEquationSeparate", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_STENCIL_FUNC_SEPARATE = find(lookup, c20, "glStencilFuncSeparate", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_STENCIL_OP_SEPARATE = find(lookup, c20, "glStencilOpSeparate", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_STENCIL_MASK_SEPARATE = find(lookup, c20, "glStencilMaskSeparate", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_DRAW_BUFFERS_ARR = find(lookup, c20, "glDrawBuffers", MethodType.methodType(void.class, int[].class));
        MH_GL_CREATE_PROGRAM = find(lookup, c20, "glCreateProgram", MethodType.methodType(int.class));
        MH_GL_DELETE_PROGRAM = find(lookup, c20, "glDeleteProgram", MethodType.methodType(void.class, int.class));
        MH_GL_CREATE_SHADER = find(lookup, c20, "glCreateShader", MethodType.methodType(int.class, int.class));
        MH_GL_DELETE_SHADER = find(lookup, c20, "glDeleteShader", MethodType.methodType(void.class, int.class));
        MH_GL_ATTACH_SHADER = find(lookup, c20, "glAttachShader", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_SHADER_SOURCE = find(lookup, c20, "glShaderSource", MethodType.methodType(void.class, int.class, CharSequence.class));
        MH_GL_COMPILE_SHADER = find(lookup, c20, "glCompileShader", MethodType.methodType(void.class, int.class));
        MH_GL_LINK_PROGRAM = find(lookup, c20, "glLinkProgram", MethodType.methodType(void.class, int.class));
        MH_GL_GET_SHADERI = find(lookup, c20, "glGetShaderi", MethodType.methodType(int.class, int.class, int.class));
        MH_GL_GET_SHADER_INFO_LOG = find(lookup, c20, "glGetShaderInfoLog", MethodType.methodType(String.class, int.class));
        MH_GL_GET_PROGRAMI = find(lookup, c20, "glGetProgrami", MethodType.methodType(int.class, int.class, int.class));
        MH_GL_GET_PROGRAM_INFO_LOG = find(lookup, c20, "glGetProgramInfoLog", MethodType.methodType(String.class, int.class));
        MH_GL_GET_UNIFORM_LOCATION = find(lookup, c20, "glGetUniformLocation", MethodType.methodType(int.class, int.class, CharSequence.class));
        MH_GL_UNIFORM_1I = find(lookup, c20, "glUniform1i", MethodType.methodType(void.class, int.class, int.class));

        MH_GL_GEN_FRAMEBUFFERS = find(lookup, c30, "glGenFramebuffers", MethodType.methodType(int.class));
        MH_GL_DELETE_FRAMEBUFFERS = find(lookup, c30, "glDeleteFramebuffers", MethodType.methodType(void.class, int.class));
        MH_GL_BIND_FRAMEBUFFER = find(lookup, c30, "glBindFramebuffer", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_FRAMEBUFFER_TEXTURE_2D = find(lookup, c30, "glFramebufferTexture2D", MethodType.methodType(void.class, int.class, int.class, int.class, int.class, int.class));
        MH_GL_FRAMEBUFFER_RENDERBUFFER = find(lookup, c30, "glFramebufferRenderbuffer", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_CHECK_FRAMEBUFFER_STATUS = find(lookup, c30, "glCheckFramebufferStatus", MethodType.methodType(int.class, int.class));
        MH_GL_BLIT_FRAMEBUFFER = find(lookup, c30, "glBlitFramebuffer", MethodType.methodType(
                void.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class, int.class));
        MH_GL_GEN_RENDERBUFFERS = find(lookup, c30, "glGenRenderbuffers", MethodType.methodType(int.class));
        MH_GL_DELETE_RENDERBUFFERS = find(lookup, c30, "glDeleteRenderbuffers", MethodType.methodType(void.class, int.class));
        MH_GL_BIND_RENDERBUFFER = find(lookup, c30, "glBindRenderbuffer", MethodType.methodType(void.class, int.class, int.class));
        MH_GL_RENDERBUFFER_STORAGE = find(lookup, c30, "glRenderbufferStorage", MethodType.methodType(void.class, int.class, int.class, int.class, int.class));
        MH_GL_GEN_VERTEX_ARRAYS = find(lookup, c30, "glGenVertexArrays", MethodType.methodType(int.class));
        MH_GL_DELETE_VERTEX_ARRAYS = find(lookup, c30, "glDeleteVertexArrays", MethodType.methodType(void.class, int.class));
        MH_GL_BIND_VERTEX_ARRAY = find(lookup, c30, "glBindVertexArray", MethodType.methodType(void.class, int.class));
        MH_GL_COLOR_MASKI = find(lookup, c30, "glColorMaski", MethodType.methodType(void.class, int.class, boolean.class, boolean.class, boolean.class, boolean.class));
        MH_GL_GET_INTEGERI = find(lookup, c30, "glGetIntegeri", MethodType.methodType(int.class, int.class, int.class));
        MH_GL_GET_INTEGERI_V_ARR = find(lookup, c30, "glGetIntegeri_v", MethodType.methodType(void.class, int.class, int.class, int[].class));
        MH_GL_BIND_BUFFER_BASE = find(lookup, c30, "glBindBufferBase", MethodType.methodType(void.class, int.class, int.class, int.class));
        MH_GL_BIND_BUFFER_RANGE = find(lookup, c30, "glBindBufferRange", MethodType.methodType(void.class, int.class, int.class, int.class, long.class, long.class));

        MH_GL_GET_INTEGER64I = find(lookup, c32, "glGetInteger64i", MethodType.methodType(long.class, int.class, int.class));

        MH_GL_BIND_SAMPLER = find(lookup, c33, "glBindSampler", MethodType.methodType(void.class, int.class, int.class));
    }

    private static final boolean STRICT_GL_ERRORS = Boolean.getBoolean("muonium.skija.strictGlErrors");
    private static final int BACKDROP_ERROR_VERIFY_CALLS = 8;
    private static int backdropErrorChecksRemaining = BACKDROP_ERROR_VERIFY_CALLS;

    private static volatile boolean capsProbed;
    private static boolean capGl30;
    private static boolean capGl31;
    private static boolean capGl32;
    private static boolean capGl33;
    private static boolean capSamplers;
    private static boolean capUbo;
    private static boolean capSrgb;
    private static boolean capVao;

    private RawGL() {
    }

    private static Class<?> loadGlClass(String simpleName) {
        try {
            return Class.forName(GL_PKG + simpleName, false, RawGL.class.getClassLoader());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static MethodHandle find(MethodHandles.Lookup lookup, Class<?> owner, String name, MethodType type) {
        if (owner == null) {
            return null;
        }
        try {
            return lookup.findStatic(owner, name, type);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) {
            throw re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        throw new RuntimeException(t);
    }

    private static void probeCapabilitiesOnce() {
        if (capsProbed) {
            return;
        }
        capsProbed = true;
        if (MH_GET_CAPABILITIES == null) {
            return;
        }
        try {
            Object caps = MH_GET_CAPABILITIES.invoke();
            if (caps == null) {
                return;
            }
            capGl30 = readBool(caps, "OpenGL30");
            capGl31 = readBool(caps, "OpenGL31");
            capGl32 = readBool(caps, "OpenGL32");
            capGl33 = readBool(caps, "OpenGL33");
            capSamplers = capGl33 || readBool(caps, "GL_ARB_sampler_objects");
            capUbo = capGl31 || readBool(caps, "GL_ARB_uniform_buffer_object");
            capSrgb = capGl30 || readBool(caps, "GL_ARB_framebuffer_sRGB");
            capVao = capGl30 || readBool(caps, "GL_ARB_vertex_array_object");
        } catch (Throwable ignored) {
        }
    }

    private static boolean readBool(Object target, String fieldName) {
        try {
            Field f = target.getClass().getField(fieldName);
            return f.getBoolean(target);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean hasOpenGL30() {
        probeCapabilitiesOnce();
        return capGl30;
    }

    public static boolean hasOpenGL31() {
        probeCapabilitiesOnce();
        return capGl31;
    }

    public static boolean hasOpenGL32() {
        probeCapabilitiesOnce();
        return capGl32;
    }

    public static boolean hasOpenGL33() {
        probeCapabilitiesOnce();
        return capGl33;
    }

    public static boolean hasSamplerObjects() {
        probeCapabilitiesOnce();
        return capSamplers && MH_GL_BIND_SAMPLER != null;
    }

    public static boolean hasUniformBuffers() {
        probeCapabilitiesOnce();
        return capUbo && capGl32 && MH_GL_GET_INTEGERI != null && MH_GL_GET_INTEGER64I != null
                && MH_GL_BIND_BUFFER_BASE != null && MH_GL_BIND_BUFFER_RANGE != null;
    }

    public static boolean hasFramebufferSrgb() {
        probeCapabilitiesOnce();
        return capSrgb;
    }

    public static boolean hasVertexArrays() {
        probeCapabilitiesOnce();
        return capVao && MH_GL_BIND_VERTEX_ARRAY != null;
    }

    public static boolean isCoreProfile() {
        try {
            if (!hasOpenGL32()) {
                return false;
            }
            int mask = glGetInteger(GL_CONTEXT_PROFILE_MASK);
            while (glGetError() != GL_NO_ERROR) {
                // drain
            }
            return (mask & GL_CONTEXT_CORE_PROFILE_BIT) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ---- GL11 ----

    public static int glGetError() {
        if (AngelicaBackendBridge.isSdlGpu()) {
            return GL_NO_ERROR;
        }
        try {
            return (int) MH_GL_GET_ERROR.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    /**
     * 专供 {@code GlassBackdrop} 稳态热路径使用的节流错误检查：
     * 首次建立与每次重新分配纹理/FBO 后的前几次采集走真实 {@link #glGetError()} 验证，
     * 验证通过后稳态下直接返回 {@link #GL_NO_ERROR}，避免在 NVIDIA + 光影下每秒触发上百次
     * 驱动管线同步停顿（可通过 {@code -Dmuonium.skija.strictGlErrors=true} 强制逐帧检查）。
     */
    public static int glGetErrorBackdrop() {
        if (AngelicaBackendBridge.isSdlGpu()) {
            return GL_NO_ERROR;
        }
        if (STRICT_GL_ERRORS) {
            return glGetError();
        }
        if (backdropErrorChecksRemaining > 0) {
            int err = glGetError();
            if (err == GL_NO_ERROR) {
                backdropErrorChecksRemaining--;
            }
            return err;
        }
        return GL_NO_ERROR;
    }

    public static void rearmBackdropErrorChecks() {
        backdropErrorChecksRemaining = BACKDROP_ERROR_VERIFY_CALLS;
    }

    public static String glGetString(int name) {
        try {
            return (String) MH_GL_GET_STRING.invokeExact(name);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean glGetBoolean(int pname) {
        try {
            return (boolean) MH_GL_GET_BOOLEAN.invokeExact(pname);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGetInteger(int pname) {
        try {
            return (int) MH_GL_GET_INTEGER.invokeExact(pname);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glGetIntegerv(int pname, int[] params) {
        try {
            MH_GL_GET_INTEGERV_ARR.invokeExact(pname, params);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static float glGetFloat(int pname) {
        try {
            return (float) MH_GL_GET_FLOAT.invokeExact(pname);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glGetFloatv(int pname, float[] params) {
        try {
            MH_GL_GET_FLOATV_ARR.invokeExact(pname, params);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static boolean glIsEnabled(int cap) {
        try {
            return (boolean) MH_GL_IS_ENABLED.invokeExact(cap);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glEnable(int cap) {
        try {
            MH_GL_ENABLE.invokeExact(cap);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDisable(int cap) {
        try {
            MH_GL_DISABLE.invokeExact(cap);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glViewport(int x, int y, int width, int height) {
        try {
            MH_GL_VIEWPORT.invokeExact(x, y, width, height);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glScissor(int x, int y, int width, int height) {
        try {
            MH_GL_SCISSOR.invokeExact(x, y, width, height);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glColorMask(boolean red, boolean green, boolean blue, boolean alpha) {
        try {
            MH_GL_COLOR_MASK.invokeExact(red, green, blue, alpha);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDepthMask(boolean flag) {
        try {
            MH_GL_DEPTH_MASK.invokeExact(flag);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDepthFunc(int func) {
        try {
            MH_GL_DEPTH_FUNC.invokeExact(func);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDepthRange(double nearVal, double farVal) {
        try {
            MH_GL_DEPTH_RANGE.invokeExact(nearVal, farVal);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glCullFace(int mode) {
        try {
            MH_GL_CULL_FACE.invokeExact(mode);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glFrontFace(int dir) {
        try {
            MH_GL_FRONT_FACE.invokeExact(dir);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glPolygonOffset(float factor, float units) {
        try {
            MH_GL_POLYGON_OFFSET.invokeExact(factor, units);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glPolygonMode(int face, int mode) {
        try {
            MH_GL_POLYGON_MODE.invokeExact(face, mode);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glLogicOp(int opcode) {
        try {
            MH_GL_LOGIC_OP.invokeExact(opcode);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glAlphaFunc(int func, float ref) {
        try {
            MH_GL_ALPHA_FUNC.invokeExact(func, ref);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glPixelStorei(int pname, int param) {
        try {
            MH_GL_PIXEL_STOREI.invokeExact(pname, param);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glClearColor(float red, float green, float blue, float alpha) {
        try {
            MH_GL_CLEAR_COLOR.invokeExact(red, green, blue, alpha);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glClear(int mask) {
        try {
            MH_GL_CLEAR.invokeExact(mask);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDrawBuffer(int buf) {
        try {
            MH_GL_DRAW_BUFFER.invokeExact(buf);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glReadBuffer(int src) {
        try {
            MH_GL_READ_BUFFER.invokeExact(src);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDrawArrays(int mode, int first, int count) {
        try {
            MH_GL_DRAW_ARRAYS.invokeExact(mode, first, count);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGenTextures() {
        try {
            return (int) MH_GL_GEN_TEXTURES.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDeleteTextures(int texture) {
        try {
            MH_GL_DELETE_TEXTURES.invokeExact(texture);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBindTexture(int target, int texture) {
        try {
            MH_GL_BIND_TEXTURE.invokeExact(target, texture);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glTexParameteri(int target, int pname, int param) {
        try {
            MH_GL_TEX_PARAMETERI.invokeExact(target, pname, param);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glTexImage2D(int target, int level, int internalformat, int width, int height,
                                    int border, int format, int type, ByteBuffer pixels) {
        backdropErrorChecksRemaining = BACKDROP_ERROR_VERIFY_CALLS;
        try {
            MH_GL_TEX_IMAGE_2D.invokeExact(target, level, internalformat, width, height, border, format, type, pixels);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL13 ----

    public static void glActiveTexture(int texture) {
        try {
            MH_GL_ACTIVE_TEXTURE.invokeExact(texture);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL14 ----

    public static void glBlendFuncSeparate(int sfactorRGB, int dfactorRGB, int sfactorAlpha, int dfactorAlpha) {
        try {
            MH_GL_BLEND_FUNC_SEPARATE.invokeExact(sfactorRGB, dfactorRGB, sfactorAlpha, dfactorAlpha);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBlendColor(float red, float green, float blue, float alpha) {
        try {
            MH_GL_BLEND_COLOR.invokeExact(red, green, blue, alpha);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL15 ----

    public static void glBindBuffer(int target, int buffer) {
        try {
            MH_GL_BIND_BUFFER.invokeExact(target, buffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL20 ----

    public static void glUseProgram(int program) {
        try {
            MH_GL_USE_PROGRAM.invokeExact(program);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBlendEquationSeparate(int modeRGB, int modeAlpha) {
        try {
            MH_GL_BLEND_EQUATION_SEPARATE.invokeExact(modeRGB, modeAlpha);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glStencilFuncSeparate(int face, int func, int ref, int mask) {
        try {
            MH_GL_STENCIL_FUNC_SEPARATE.invokeExact(face, func, ref, mask);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glStencilOpSeparate(int face, int sfail, int dpfail, int dppass) {
        try {
            MH_GL_STENCIL_OP_SEPARATE.invokeExact(face, sfail, dpfail, dppass);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glStencilMaskSeparate(int face, int mask) {
        try {
            MH_GL_STENCIL_MASK_SEPARATE.invokeExact(face, mask);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDrawBuffers(int[] bufs) {
        try {
            MH_GL_DRAW_BUFFERS_ARR.invokeExact(bufs);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glCreateProgram() {
        try {
            return (int) MH_GL_CREATE_PROGRAM.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDeleteProgram(int program) {
        try {
            MH_GL_DELETE_PROGRAM.invokeExact(program);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glCreateShader(int type) {
        try {
            return (int) MH_GL_CREATE_SHADER.invokeExact(type);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDeleteShader(int shader) {
        try {
            MH_GL_DELETE_SHADER.invokeExact(shader);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glAttachShader(int program, int shader) {
        try {
            MH_GL_ATTACH_SHADER.invokeExact(program, shader);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glShaderSource(int shader, CharSequence string) {
        try {
            MH_GL_SHADER_SOURCE.invokeExact(shader, string);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glCompileShader(int shader) {
        try {
            MH_GL_COMPILE_SHADER.invokeExact(shader);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glLinkProgram(int program) {
        try {
            MH_GL_LINK_PROGRAM.invokeExact(program);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGetShaderi(int shader, int pname) {
        try {
            return (int) MH_GL_GET_SHADERI.invokeExact(shader, pname);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static String glGetShaderInfoLog(int shader) {
        try {
            return (String) MH_GL_GET_SHADER_INFO_LOG.invokeExact(shader);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGetProgrami(int program, int pname) {
        try {
            return (int) MH_GL_GET_PROGRAMI.invokeExact(program, pname);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static String glGetProgramInfoLog(int program) {
        try {
            return (String) MH_GL_GET_PROGRAM_INFO_LOG.invokeExact(program);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGetUniformLocation(int program, CharSequence name) {
        try {
            return (int) MH_GL_GET_UNIFORM_LOCATION.invokeExact(program, name);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glUniform1i(int location, int v0) {
        try {
            MH_GL_UNIFORM_1I.invokeExact(location, v0);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL30 ----

    public static int glGenFramebuffers() {
        try {
            return (int) MH_GL_GEN_FRAMEBUFFERS.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDeleteFramebuffers(int framebuffer) {
        try {
            MH_GL_DELETE_FRAMEBUFFERS.invokeExact(framebuffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBindFramebuffer(int target, int framebuffer) {
        try {
            MH_GL_BIND_FRAMEBUFFER.invokeExact(target, framebuffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glFramebufferTexture2D(int target, int attachment, int textarget, int texture, int level) {
        backdropErrorChecksRemaining = BACKDROP_ERROR_VERIFY_CALLS;
        try {
            MH_GL_FRAMEBUFFER_TEXTURE_2D.invokeExact(target, attachment, textarget, texture, level);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glFramebufferRenderbuffer(int target, int attachment, int renderbuffertarget, int renderbuffer) {
        try {
            MH_GL_FRAMEBUFFER_RENDERBUFFER.invokeExact(target, attachment, renderbuffertarget, renderbuffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glCheckFramebufferStatus(int target) {
        try {
            return (int) MH_GL_CHECK_FRAMEBUFFER_STATUS.invokeExact(target);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBlitFramebuffer(int srcX0, int srcY0, int srcX1, int srcY1,
                                         int dstX0, int dstY0, int dstX1, int dstY1,
                                         int mask, int filter) {
        try {
            MH_GL_BLIT_FRAMEBUFFER.invokeExact(srcX0, srcY0, srcX1, srcY1, dstX0, dstY0, dstX1, dstY1, mask, filter);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGenRenderbuffers() {
        try {
            return (int) MH_GL_GEN_RENDERBUFFERS.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDeleteRenderbuffers(int renderbuffer) {
        try {
            MH_GL_DELETE_RENDERBUFFERS.invokeExact(renderbuffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBindRenderbuffer(int target, int renderbuffer) {
        try {
            MH_GL_BIND_RENDERBUFFER.invokeExact(target, renderbuffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glRenderbufferStorage(int target, int internalformat, int width, int height) {
        try {
            MH_GL_RENDERBUFFER_STORAGE.invokeExact(target, internalformat, width, height);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGenVertexArrays() {
        try {
            return (int) MH_GL_GEN_VERTEX_ARRAYS.invokeExact();
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glDeleteVertexArrays(int array) {
        try {
            MH_GL_DELETE_VERTEX_ARRAYS.invokeExact(array);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBindVertexArray(int array) {
        try {
            MH_GL_BIND_VERTEX_ARRAY.invokeExact(array);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glColorMaski(int buf, boolean r, boolean g, boolean b, boolean a) {
        try {
            MH_GL_COLOR_MASKI.invokeExact(buf, r, g, b, a);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static int glGetIntegeri(int target, int index) {
        try {
            return (int) MH_GL_GET_INTEGERI.invokeExact(target, index);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glGetIntegeri_v(int target, int index, int[] data) {
        try {
            MH_GL_GET_INTEGERI_V_ARR.invokeExact(target, index, data);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBindBufferBase(int target, int index, int buffer) {
        try {
            MH_GL_BIND_BUFFER_BASE.invokeExact(target, index, buffer);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    public static void glBindBufferRange(int target, int index, int buffer, long offset, long size) {
        try {
            MH_GL_BIND_BUFFER_RANGE.invokeExact(target, index, buffer, offset, size);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL32 ----

    public static long glGetInteger64i(int target, int index) {
        try {
            return (long) MH_GL_GET_INTEGER64I.invokeExact(target, index);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }

    // ---- GL33 ----

    public static void glBindSampler(int unit, int sampler) {
        try {
            MH_GL_BIND_SAMPLER.invokeExact(unit, sampler);
        } catch (Throwable t) {
            throw rethrow(t);
        }
    }
}
