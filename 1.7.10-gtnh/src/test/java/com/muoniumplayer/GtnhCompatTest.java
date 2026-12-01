package com.muoniumplayer;

import com.muoniumplayer.compat.lwjgl2.Keyboard;
import com.muoniumplayer.compat.mc.WorldBillboard;
import com.muoniumplayer.party.MpProto;
import com.muoniumplayer.party.net.MpNetForge1710;
import com.muoniumplayer.render.skija.RawGL;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class GtnhCompatTest {

    @Test
    @DisplayName("GTNH client identity and Forge 1.7.10 channel constraints")
    void clientIdentityAndChannels() {
        assertEquals("muonium", MuoniumPlayerClient.MOD_ID);
        assertEquals("1.7.10", MuoniumPlayerClient.MC_VERSION);
        assertEquals("2.7.1", MuoniumPlayerClient.MOD_VERSION);
        assertEquals("gtnh", MuoniumPlayerClient.loaderId());

        assertEquals(MpProto.NAMESPACE + ":" + MpProto.C2S_PATH, MpNetForge1710.C2S_CHANNEL);
        assertEquals(MpProto.NAMESPACE + ":" + MpProto.S2C_PATH, MpNetForge1710.S2C_CHANNEL);
        // Forge 1.7.10 FML channel name hard limit is 20 characters
        assertTrue(MpNetForge1710.C2S_CHANNEL.length() <= 20, "C2S channel exceeds 20-char 1.7.10 limit");
        assertTrue(MpNetForge1710.S2C_CHANNEL.length() <= 20, "S2S channel exceeds 20-char 1.7.10 limit");
    }

    @Test
    @DisplayName("LWJGL 2 default hotkey constants match standard keybindings")
    void lwjgl2KeyConstants() {
        assertEquals(0x00, Keyboard.KEY_NONE);
        assertEquals(0x01, Keyboard.KEY_ESCAPE);
        assertEquals(0x21, Keyboard.KEY_F);
        assertEquals(0x36, Keyboard.KEY_RSHIFT);
        assertEquals(0x37, Keyboard.KEY_MULTIPLY);
        assertEquals(0x4A, Keyboard.KEY_SUBTRACT);
        assertEquals(0x4E, Keyboard.KEY_ADD);
        assertEquals(0xC9, Keyboard.KEY_PRIOR);
        assertEquals(0xD1, Keyboard.KEY_NEXT);
    }

    @Test
    @DisplayName("Core-Profile 3D billboard matrix math maps world-forward and text axes accurately")
    void billboardMatrixMath() throws Exception {
        Class<?> mat4 = Class.forName("com.muoniumplayer.compat.mc.WorldBillboard$Mat4");
        Method identity = mat4.getDeclaredMethod("identity", float[].class);
        Method perspective = mat4.getDeclaredMethod("perspective", float[].class, float.class, float.class, float.class, float.class);
        Method mul = mat4.getDeclaredMethod("mul", float[].class, float[].class, float[].class);
        Method translate = mat4.getDeclaredMethod("translate", float[].class, float.class, float.class, float.class);
        Method scale = mat4.getDeclaredMethod("scale", float[].class, float.class, float.class, float.class);
        Method rotateX = mat4.getDeclaredMethod("rotateX", float[].class, float.class);
        Method rotateY = mat4.getDeclaredMethod("rotateY", float[].class, float.class);
        identity.setAccessible(true);
        perspective.setAccessible(true);
        mul.setAccessible(true);
        translate.setAccessible(true);
        scale.setAccessible(true);
        rotateX.setAccessible(true);
        rotateY.setAccessible(true);

        float[] proj = new float[16];
        float[] view = new float[16];
        float[] mvp = new float[16];
        perspective.invoke(null, proj, 70f, 16f / 9f, 0.05f, 256f);

        // Camera facing +Z (yaw=0, pitch=0) -> view = rotateY(180 deg)
        identity.invoke(null, view);
        rotateX.invoke(null, view, 0f);
        rotateY.invoke(null, view, (float) Math.toRadians(180.0));

        // Billboard at (0, 0, +6) facing camera (yaw=0, pitch=0), scale = 0.03
        translate.invoke(null, view, 0f, 0f, 6f);
        rotateY.invoke(null, view, 0f);
        rotateX.invoke(null, view, 0f);
        scale.invoke(null, view, -0.03f, -0.03f, 0.03f);
        mul.invoke(null, proj, view, mvp);

        // Origin (0, 0, 0) on billboard must project to screen center (NDC 0, 0) in front of camera
        float[] center = project(mvp, 0f, 0f, 0f);
        assertEquals(0f, center[0], 1e-4f);
        assertEquals(0f, center[1], 1e-4f);
        assertTrue(center[2] > -1f && center[2] < 1f, "Billboard center must lie inside NDC depth range");

        // Positive text pixel (+10, +10) must project to RIGHT (+X) and DOWN (-Y in NDC)
        float[] br = project(mvp, 10f, 10f, 0f);
        assertTrue(br[0] > 0.01f, "+X text coordinate must map right in NDC, got " + br[0]);
        assertTrue(br[1] < -0.01f, "+Y text coordinate must map down in NDC, got " + br[1]);

        // Test camera facing -X (yaw=90 deg), billboard at (-6, 0, 0)
        identity.invoke(null, view);
        rotateX.invoke(null, view, 0f);
        rotateY.invoke(null, view, (float) Math.toRadians(270.0));
        translate.invoke(null, view, -6f, 0f, 0f);
        mul.invoke(null, proj, view, mvp);
        float[] westCenter = project(mvp, 0f, 0f, 0f);
        assertEquals(0f, westCenter[0], 1e-4f);
        assertEquals(0f, westCenter[1], 1e-4f);
        assertTrue(westCenter[2] > -1f && westCenter[2] < 1f);
    }

    private static float[] project(float[] m, float x, float y, float z) {
        float cx = m[0] * x + m[4] * y + m[8] * z + m[12];
        float cy = m[1] * x + m[5] * y + m[9] * z + m[13];
        float cz = m[2] * x + m[6] * y + m[10] * z + m[14];
        float cw = m[3] * x + m[7] * y + m[11] * z + m[15];
        assertTrue(cw > 0f, "Clip W must be positive for visible billboard vertex, got " + cw);
        return new float[] {cx / cw, cy / cw, cz / cw};
    }

    @Test
    @DisplayName("Shared muonium-common contains zero direct net.minecraft.* references")
    void sharedCommonFreeOfMinecraftImports() throws IOException {
        Path commonRoot = Paths.get("..", "muonium-common", "src", "main", "java").toAbsolutePath().normalize();
        if (!Files.isDirectory(commonRoot)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(commonRoot)) {
            List<Path> files = walk.filter(p -> p.toString().endsWith(".java")).toList();
            assertTrue(files.size() > 500, "Expected muonium-common Java sources at " + commonRoot);
            for (Path file : files) {
                String src = Files.readString(file, StandardCharsets.UTF_8);
                for (String line : src.split("\\R")) {
                    String trimmed = line.trim();
                    if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) {
                        continue;
                    }
                    assertFalse(trimmed.contains("net.minecraft."),
                            "Shared muonium-common must not reference net.minecraft.*: " + file + " -> " + trimmed);
                }
            }
        }
    }

    @Test
    @DisplayName("RawGL resolves every LWJGL 3 MethodHandle without leaving GL* references for Angelica GLSMRedirector")
    void rawGlBindsAllHandlesAndIsolatesSkija() throws Exception {
        int handleCount = 0;
        for (Field f : RawGL.class.getDeclaredFields()) {
            if (MethodHandle.class.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                Object val = f.get(null);
                assertNotNull(val, "RawGL MethodHandle failed to bind against LWJGL 3: " + f.getName());
                handleCount++;
            }
        }
        assertTrue(handleCount >= 55, "Expected at least 55 bound RawGL MethodHandles, got " + handleCount);

        Set<String> rawGlMethods = new HashSet<>();
        for (Method m : RawGL.class.getDeclaredMethods()) {
            if (Modifier.isPublic(m.getModifiers()) && Modifier.isStatic(m.getModifiers())) {
                rawGlMethods.add(m.getName() + MethodType.methodType(m.getReturnType(), m.getParameterTypes()).toMethodDescriptorString());
            }
        }

        // Verify RawGL, SkijaHost, GlassBackdrop, and SkijaTrailRenderer never invoke GL11..GL33 directly,
        // and every RawGL call resolves to a real public static method with exact descriptor match.
        String[] fullyCleanClasses = {
                "com/muoniumplayer/render/skija/RawGL.class",
                "com/muoniumplayer/render/skija/SkijaHost.class",
                "com/muoniumplayer/render/skija/SkijaHost$GlSnapshot.class",
                "com/muoniumplayer/render/skija/GlassBackdrop.class",
        };
        for (String res : fullyCleanClasses) {
            byte[] bytes = readClassResource(res);
            String ascii = new String(bytes, StandardCharsets.ISO_8859_1);
            assertFalse(ascii.contains("org/lwjgl/opengl/GL"),
                    res + " must not contain org/lwjgl/opengl/GL in constant pool (Angelica GLSMRedirector would intercept it)");
            verifyRawGlCalls(res, bytes, rawGlMethods);
        }

        String[] routedTrailClasses = {
                "com/muoniumplayer/render/skija/SkijaTrailRenderer.class",
                "com/muoniumplayer/render/skija/SkijaTrailRenderer$Target.class",
        };
        for (String res : routedTrailClasses) {
            byte[] bytes = readClassResource(res);
            verifyRawGlCalls(res, bytes, rawGlMethods);
        }

        // Verify GlassBackdrop routes glGetError() through RawGL.glGetErrorBackdrop() to avoid
        // steady-state NVIDIA pipeline stalls while still verifying startup/resize captures.
        List<String[]> backdropRefs = readMethodRefs(readClassResource("com/muoniumplayer/render/skija/GlassBackdrop.class"));
        boolean callsThrottledError = backdropRefs.stream().anyMatch(ref ->
                "com/muoniumplayer/render/skija/RawGL".equals(ref[0])
                        && "glGetErrorBackdrop".equals(ref[1])
                        && "()I".equals(ref[2]));
        boolean callsRawUnthrottledError = backdropRefs.stream().anyMatch(ref ->
                "com/muoniumplayer/render/skija/RawGL".equals(ref[0])
                        && "glGetError".equals(ref[1])
                        && "()I".equals(ref[2]));
        assertTrue(callsThrottledError, "GlassBackdrop must route glGetError() to RawGL.glGetErrorBackdrop()");
        assertFalse(callsRawUnthrottledError, "GlassBackdrop must not call unthrottled RawGL.glGetError()");

        // Verify SkijaImages has the SDL_GPU/Vulkan ASM bridge hook for raster textures
        List<String[]> skijaImgRefs = readMethodRefs(readClassResource("com/muoniumplayer/render/skija/SkijaImages.class"));
        assertTrue(skijaImgRefs.stream().anyMatch(ref ->
                        "com/muoniumplayer/render/skija/AngelicaBackendBridge".equals(ref[0])
                                && "isSdlGpu".equals(ref[1]) && "()Z".equals(ref[2])),
                "SkijaImages.wrap must check AngelicaBackendBridge.isSdlGpu()");
        assertTrue(skijaImgRefs.stream().anyMatch(ref ->
                        "com/muoniumplayer/render/skija/AngelicaBackendBridge".equals(ref[0])
                                && "wrapRasterImage".equals(ref[1])
                                && "(III)Lio/github/humbleui/skija/Image;".equals(ref[2])),
                "SkijaImages.wrap must route to AngelicaBackendBridge.wrapRasterImage in SDL_GPU mode");
    }

    @Test
    @DisplayName("AngelicaBackendBridge safely falls back without Angelica and manages CPU raster textures")
    void angelicaBackendBridgeRasterStore() throws Exception {
        Class<?> bridge = Class.forName("com.muoniumplayer.render.skija.AngelicaBackendBridge");
        Method isSdlGpu = bridge.getMethod("isSdlGpu");
        assertFalse((boolean) isSdlGpu.invoke(null), "isSdlGpu() must be false outside Angelica SDL_GPU");

        Method genId = bridge.getMethod("genRasterTextureId");
        Method bind = bridge.getMethod("bindRasterTexture", int.class, int.class);
        Method texImgInt = bridge.getMethod("rasterTexImage2D", int.class, int.class, int.class, int.class, int.class, java.nio.IntBuffer.class);
        Method texSubInt = bridge.getMethod("rasterTexSubImage2D", int.class, int.class, int.class, int.class, int.class, int.class, int.class, java.nio.IntBuffer.class);
        Method del = bridge.getMethod("deleteRasterTexture", int.class);
        Method clear = bridge.getMethod("clearRasterImages");

        int id = (int) genId.invoke(null);
        assertTrue(id >= 100_000);
        bind.invoke(null, 0x0DE1, id);
        texImgInt.invoke(null, 0x0DE1, 0, 4, 4, 0x80E1, null);
        java.nio.IntBuffer row = java.nio.IntBuffer.wrap(new int[] {0xFF112233, 0xFF445566, 0xFF778899, 0xFFAABBCC});
        texSubInt.invoke(null, 0x0DE1, 0, 0, 1, 4, 1, 0x80E1, row);
        del.invoke(null, id);
        clear.invoke(null);
    }

    @Test
    @DisplayName("WorldBillboard 3-layer QuadBucket batches glyphs cleanly and auto-grows capacity")
    void worldBillboardQuadBucketBatching() throws Exception {
        Class<?> bucketClass = Class.forName("com.muoniumplayer.compat.mc.WorldBillboard$QuadBucket");
        var ctor = bucketClass.getDeclaredConstructor(boolean.class);
        ctor.setAccessible(true);
        Object bucket = ctor.newInstance(true);

        Method isEmpty = bucketClass.getDeclaredMethod("isEmpty");
        Method reset = bucketClass.getDeclaredMethod("reset");
        Method appendQuad = bucketClass.getDeclaredMethod("appendQuad",
                int.class,
                float.class, float.class, float.class, float.class,
                float.class, float.class, float.class, float.class,
                float.class, float.class, float.class, float.class,
                float.class, float.class, float.class, float.class,
                int.class);
        Field floatCountField = bucketClass.getDeclaredField("floatCount");
        Field texIdField = bucketClass.getDeclaredField("texId");
        isEmpty.setAccessible(true);
        reset.setAccessible(true);
        appendQuad.setAccessible(true);
        floatCountField.setAccessible(true);
        texIdField.setAccessible(true);

        assertTrue((boolean) isEmpty.invoke(bucket));
        // Exceed initial 128-quad capacity to verify growth path
        for (int i = 0; i < 160; i++) {
            appendQuad.invoke(bucket, 42,
                    0f, 0f, 0f, 0f,
                    0f, 1f, 0f, 1f,
                    1f, 1f, 1f, 1f,
                    1f, 0f, 1f, 0f,
                    0xFFFFFFFF);
        }
        assertFalse((boolean) isEmpty.invoke(bucket));
        assertEquals(42, texIdField.getInt(bucket));
        assertEquals(160 * 6 * 9, floatCountField.getInt(bucket));

        reset.invoke(bucket);
        assertTrue((boolean) isEmpty.invoke(bucket));
        assertEquals(0, texIdField.getInt(bucket));
        assertEquals(0, floatCountField.getInt(bucket));
    }

    private static byte[] readClassResource(String resourcePath) throws IOException {
        try (InputStream in = GtnhCompatTest.class.getClassLoader().getResourceAsStream(resourcePath)) {
            assertNotNull(in, "Missing compiled class resource: " + resourcePath);
            return in.readAllBytes();
        }
    }

    private static void verifyRawGlCalls(String classPath, byte[] bytes, Set<String> rawGlMethods) throws IOException {
        for (String[] ref : readMethodRefs(bytes)) {
            String owner = ref[0];
            String mName = ref[1];
            String mDesc = ref[2];
            if ("com/muoniumplayer/render/skija/RawGL".equals(owner)
                    && !"com/muoniumplayer/render/skija/RawGL.class".equals(classPath)) {
                String key = mName + mDesc;
                assertTrue(rawGlMethods.contains(key),
                        classPath + " calls missing RawGL method: " + key);
            } else if (owner != null && owner.startsWith("org/lwjgl/opengl/GL")
                    && !"org/lwjgl/opengl/GL".equals(owner)) {
                fail(classPath + " still calls redirected LWJGL class directly: " + owner + "." + mName + mDesc);
            }
        }
    }

    /** Parses CONSTANT_Methodref entries directly from any JVM classfile (Java 8–26). */
    private static List<String[]> readMethodRefs(byte[] classBytes) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(classBytes))) {
            assertEquals(0xCAFEBABE, in.readInt(), "Invalid classfile magic");
            in.readUnsignedShort(); // minor
            in.readUnsignedShort(); // major
            int cpCount = in.readUnsignedShort();
            String[] utf8 = new String[cpCount];
            int[] classNameIdx = new int[cpCount];
            int[] natNameIdx = new int[cpCount];
            int[] natDescIdx = new int[cpCount];
            List<int[]> methodRefs = new ArrayList<>();
            for (int i = 1; i < cpCount; i++) {
                int tag = in.readUnsignedByte();
                switch (tag) {
                    case 1 -> utf8[i] = in.readUTF();
                    case 3, 4 -> in.readInt();
                    case 5, 6 -> { in.readLong(); i++; }
                    case 7 -> classNameIdx[i] = in.readUnsignedShort();
                    case 8, 16, 19, 20 -> in.readUnsignedShort();
                    case 9, 11 -> { in.readUnsignedShort(); in.readUnsignedShort(); }
                    case 10 -> methodRefs.add(new int[] {in.readUnsignedShort(), in.readUnsignedShort()});
                    case 12 -> { natNameIdx[i] = in.readUnsignedShort(); natDescIdx[i] = in.readUnsignedShort(); }
                    case 15 -> { in.readUnsignedByte(); in.readUnsignedShort(); }
                    case 17, 18 -> { in.readUnsignedShort(); in.readUnsignedShort(); }
                    default -> throw new IOException("Unsupported constant pool tag: " + tag);
                }
            }
            List<String[]> result = new ArrayList<>(methodRefs.size());
            for (int[] mr : methodRefs) {
                String owner = utf8[classNameIdx[mr[0]]];
                int nat = mr[1];
                result.add(new String[] {owner, utf8[natNameIdx[nat]], utf8[natDescIdx[nat]]});
            }
            return result;
        }
    }

    @Test
    @DisplayName("Reobfuscated GTNH release JAR passes manifest, refmap, Multi-Release, and shading invariants")
    void releaseJarInvariants() throws IOException {
        Path jarPath = Paths.get("build", "libs",
                "MuoniumPlayer-1.7.10-gtnh-" + MuoniumPlayerClient.MOD_VERSION + ".jar");
        if (!Files.isRegularFile(jarPath)) {
            // Skip if running `test` before `reobfJar`; verified when `build` runs reobfJar first.
            return;
        }
        try (JarFile jf = new JarFile(jarPath.toFile())) {
            Manifest mf = jf.getManifest();
            assertNotNull(mf, "MANIFEST.MF missing");
            var attrs = mf.getMainAttributes();
            assertEquals("true", attrs.getValue("Lwjgl3ify-Aware"));
            assertEquals("mixins.muonium.json", attrs.getValue("MixinConfigs"));
            assertEquals("org.spongepowered.asm.launch.MixinTweaker", attrs.getValue("TweakClass"));
            assertEquals("true", attrs.getValue("FMLCorePluginContainsFMLMod"));
            assertEquals("true", attrs.getValue("ForceLoadAsMod"));

            String mcmod = readEntry(jf, "mcmod.info");
            assertTrue(mcmod.contains("\"version\": \"" + MuoniumPlayerClient.MOD_VERSION + "\""),
                    "mcmod.info version must be expanded");

            String refmap = readEntry(jf, "mixins.muonium.refmap.json");
            assertTrue(refmap.contains("func_78467_g"), "Missing SRG orientCamera mapping in refmap");
            assertTrue(refmap.contains("func_78481_a"), "Missing SRG getFOVModifier mapping in refmap");
            assertTrue(refmap.contains("func_78480_b"), "Missing SRG updateCameraAndRender mapping in refmap");
            assertTrue(refmap.contains("func_71166_b"), "Missing SRG sendMotionUpdates mapping in refmap");
            assertTrue(refmap.contains("func_76986_a"), "Missing SRG doRender mapping in refmap");
            assertTrue(refmap.contains("func_73660_a"), "Missing SRG MusicTicker.update mapping in refmap");
            assertTrue(refmap.contains("field_71428_T"), "Missing SRG Minecraft.timer mapping in refmap");
            assertTrue(refmap.contains("field_71470_ab"), "Missing SRG Minecraft.debugFPS mapping in refmap");

            // Java 9+ flattened Skija Cleanable must use java/lang/ref/Cleaner, NOT sun/misc/Cleaner
            byte[] cleanableBytes = readEntryBytes(jf, "io/github/humbleui/skija/impl/Cleanable.class");
            String cleanableAscii = new String(cleanableBytes, StandardCharsets.ISO_8859_1);
            assertTrue(cleanableAscii.contains("java/lang/ref/Cleaner"), "Cleanable.class must be Java 9+ variant");
            assertFalse(cleanableAscii.contains("sun/misc/Cleaner"), "Cleanable.class must not reference sun.misc.Cleaner");

            // Must NOT bundle duplicate Gson, Guava, LWJGL, or unrelocated org.slf4j (excluded by lwjgl3ify LaunchClassLoader)
            assertNull(jf.getJarEntry("com/google/gson/Gson.class"), "Must not shade Gson");
            assertNull(jf.getJarEntry("org/lwjgl/opengl/GL11.class"), "Must not shade LWJGL");
            assertNull(jf.getJarEntry("org/slf4j/LoggerFactory.class"), "org.slf4j must be relocated out of lwjgl3ify exclusion");

            // Must bundle Rhino, JNA, ZXing, relocated SLF4J + ServiceLoader entry, FFmpeg bindings, and Windows FFmpeg DLL
            assertNotNull(jf.getJarEntry("muonium/rhino/Context.class"), "Missing relocated Rhino");
            assertNotNull(jf.getJarEntry("com/sun/jna/Native.class"), "Missing JNA");
            assertNotNull(jf.getJarEntry("com/muoniumplayer/shaded/slf4j/LoggerFactory.class"), "Missing relocated SLF4J");
            String slf4jSvc = readEntry(jf, "META-INF/services/com.muoniumplayer.shaded.slf4j.spi.SLF4JServiceProvider").trim();
            assertEquals("com.muoniumplayer.shaded.slf4j.nop.NOPServiceProvider", slf4jSvc);
            String cineAscii = new String(readEntryBytes(jf, "com/muoniumplayer/core/cine/CineDirector.class"), StandardCharsets.ISO_8859_1);
            assertTrue(cineAscii.contains("com/muoniumplayer/shaded/slf4j/LoggerFactory"),
                    "CineDirector must reference relocated SLF4J");
            assertFalse(cineAscii.contains("org/slf4j/"),
                    "CineDirector must not reference unrelocated org/slf4j/");
            assertNotNull(jf.getJarEntry("org/bytedeco/ffmpeg/windows-x86_64/avcodec-62.dll"), "Missing FFmpeg DLL");
            assertNotNull(jf.getJarEntry("assets/muonium/lang/zh_CN.lang"), "Missing 1.7.10 zh_CN.lang");
            assertNotNull(jf.getJarEntry("META-INF/LICENSE"), "Missing Apache-2.0 LICENSE in release JAR");
            assertNotNull(jf.getJarEntry("META-INF/NOTICE"), "Missing upstream NOTICE in release JAR");
            assertNotNull(jf.getJarEntry("META-INF/licenses/folia-sonnet/AGPL-3.0.txt"), "Missing folia-sonnet AGPL-3.0 license");
            assertNotNull(jf.getJarEntry("META-INF/licenses/LICENSE-Skia.txt"), "Missing Skia license");
            assertNotNull(jf.getJarEntry("META-INF/licenses/LICENSE-Skija.txt"), "Missing Skija license");

            // Angelica GLSMRedirector isolation in final reobf JAR
            assertNotNull(jf.getJarEntry("com/muoniumplayer/render/skija/RawGL.class"), "Missing RawGL in release JAR");
            for (String isolated : new String[] {
                    "com/muoniumplayer/render/skija/RawGL.class",
                    "com/muoniumplayer/render/skija/SkijaHost.class",
                    "com/muoniumplayer/render/skija/SkijaHost$GlSnapshot.class",
                    "com/muoniumplayer/render/skija/GlassBackdrop.class"
            }) {
                String ascii = new String(readEntryBytes(jf, isolated), StandardCharsets.ISO_8859_1);
                assertFalse(ascii.contains("org/lwjgl/opengl/GL"),
                        "Release JAR entry " + isolated + " must not reference org/lwjgl/opengl/GL");
            }
            String glassAscii = new String(readEntryBytes(jf, "com/muoniumplayer/render/skija/GlassBackdrop.class"),
                    StandardCharsets.ISO_8859_1);
            assertTrue(glassAscii.contains("com/muoniumplayer/render/skija/SdlGlassBackdrop"),
                    "GlassBackdrop must be ASM-hooked to SdlGlassBackdrop for SDL_GPU/Vulkan Liquid Glass");
            assertNotNull(jf.getJarEntry("com/muoniumplayer/render/skija/SdlGlassBackdrop.class"),
                    "Missing SdlGlassBackdrop in release JAR");
        }

        // Simulate PrismLauncher GTNH LaunchClassLoader where org.slf4j.* is absent from parent classpath
        try (java.net.URLClassLoader isolated = new java.net.URLClassLoader(
                new java.net.URL[] {jarPath.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Class<?> factory = isolated.loadClass("com.muoniumplayer.shaded.slf4j.LoggerFactory");
            Object logger = factory.getMethod("getLogger", String.class).invoke(null, "gtnh-test");
            assertNotNull(logger, "Relocated SLF4J LoggerFactory must bind cleanly without system org.slf4j");
            logger.getClass().getMethod("info", String.class).invoke(logger, "relocated slf4j ok");
        } catch (ReflectiveOperationException e) {
            fail("Failed to initialize relocated SLF4J in isolated classloader: " + e);
        }
    }

    @Test
    @DisplayName("SdlGlassBackdrop ASM hooks verify cleanly and row flip forces opaque alpha")
    void sdlGlassBackdropAndFlipMath() throws Exception {
        // Verify hooked GlassBackdrop passes JVM bytecode verification when invoked
        assertEquals(0, com.muoniumplayer.render.skija.GlassBackdrop.width());
        assertEquals(0, com.muoniumplayer.render.skija.GlassBackdrop.height());
        assertEquals(0L, com.muoniumplayer.render.skija.GlassBackdrop.captures());
        assertFalse(com.muoniumplayer.render.skija.GlassBackdrop.isBroken());
        assertNull(com.muoniumplayer.render.skija.GlassBackdrop.image());

        // Verify bottom-up GL_RGBA -> top-down opaque RGBA flip
        java.nio.ByteBuffer src = java.nio.ByteBuffer.allocateDirect(2 * 2 * 4).order(java.nio.ByteOrder.nativeOrder());
        java.nio.ByteBuffer dst = java.nio.ByteBuffer.allocateDirect(2 * 2 * 4).order(java.nio.ByteOrder.nativeOrder());
        // Row 0 (bottom): pixel(0,0)=[10,20,30,0], pixel(1,0)=[40,50,60,128]
        src.put(new byte[] {10, 20, 30, 0, 40, 50, 60, (byte) 128});
        // Row 1 (top): pixel(0,1)=[70,80,90,1], pixel(1,1)=[100,110,120,255]
        src.put(new byte[] {70, 80, 90, 1, 100, 110, 120, (byte) 255});
        java.lang.reflect.Method flip = com.muoniumplayer.render.skija.AngelicaBackendBridge.class
                .getDeclaredMethod("flipRowsForceOpaque", java.nio.ByteBuffer.class, java.nio.ByteBuffer.class, int.class, int.class);
        flip.setAccessible(true);
        flip.invoke(null, src, dst, 2, 2);
        // dst Row 0 must be src Row 1 with alpha=255
        assertEquals(70, dst.get(0) & 0xFF);
        assertEquals(80, dst.get(1) & 0xFF);
        assertEquals(90, dst.get(2) & 0xFF);
        assertEquals(255, dst.get(3) & 0xFF);
        assertEquals(100, dst.get(4) & 0xFF);
        assertEquals(255, dst.get(7) & 0xFF);
        // dst Row 1 must be src Row 0 with alpha=255
        assertEquals(10, dst.get(8) & 0xFF);
        assertEquals(20, dst.get(9) & 0xFF);
        assertEquals(30, dst.get(10) & 0xFF);
        assertEquals(255, dst.get(11) & 0xFF);
        assertEquals(40, dst.get(12) & 0xFF);
        assertEquals(255, dst.get(15) & 0xFF);

        com.muoniumplayer.render.skija.SdlGlassBackdrop.invalidate();
        assertNull(com.muoniumplayer.render.skija.SdlGlassBackdrop.image());
    }

    private static String readEntry(JarFile jf, String name) throws IOException {
        return new String(readEntryBytes(jf, name), StandardCharsets.UTF_8);
    }

    private static byte[] readEntryBytes(JarFile jf, String name) throws IOException {
        JarEntry entry = jf.getJarEntry(name);
        assertNotNull(entry, "Missing JAR entry: " + name);
        try (InputStream in = jf.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }
}
