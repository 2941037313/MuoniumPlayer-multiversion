package com.muoniumplayer.compat.mc;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;

/**
 * 3D 世界歌词的光影包探测（GTNH 1.7.10）。
 *
 * <p>同时探测两条 1.7.10 光影链路：
 * <ol>
 *   <li>Angelica 1.x / 2.x 自带的 Iris API：{@code net.irisshaders.iris.api.v0.IrisApi.getInstance().isShaderPackInUse()}</li>
 *   <li>旧版 OptiFine / ShadersMod：{@code shadersmod.client.Shaders.shaderPackLoaded}</li>
 * </ol>
 * 全程反射/MethodHandle 懒解析并缓存，未安装光影时热路径零分配。</p>
 */
public final class ShaderPackProbe {

    private static final long REFRESH_INTERVAL_NANOS = 250_000_000L;

    private static volatile boolean active;
    private static volatile boolean probed;
    private static long lastRefreshNanos;

    private static volatile Object irisApiInstance;
    private static volatile MethodHandle irisPackInUse;
    private static volatile Field optifineShaderPackLoaded;
    private static boolean resolved;

    private ShaderPackProbe() {
    }

    /** 节流刷新光影状态缓存（光影切换是低频动作，每 250ms 探测一次即可避免每帧反射开销）。 */
    public static void refresh() {
        long now = System.nanoTime();
        if (probed && now - lastRefreshNanos < REFRESH_INTERVAL_NANOS) {
            return;
        }
        lastRefreshNanos = now;
        active = probePackInUse();
        probed = true;
    }

    /** 本帧光影包是否在用。 */
    public static boolean isActive() {
        if (!probed) {
            lastRefreshNanos = System.nanoTime();
            active = probePackInUse();
            probed = true;
        }
        return active;
    }

    private static boolean probePackInUse() {
        resolve();
        MethodHandle irisHandle = irisPackInUse;
        Object api = irisApiInstance;
        if (irisHandle != null && api != null) {
            try {
                if ((boolean) irisHandle.invokeExact(api)) {
                    return true;
                }
            } catch (Throwable t) {
                irisPackInUse = null;
                irisApiInstance = null;
            }
        }
        Field ofField = optifineShaderPackLoaded;
        if (ofField != null) {
            try {
                return ofField.getBoolean(null);
            } catch (Throwable t) {
                optifineShaderPackLoaded = null;
            }
        }
        return false;
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        synchronized (ShaderPackProbe.class) {
            if (resolved) {
                return;
            }
            resolved = true;
            try {
                Class<?> api = Class.forName("net.irisshaders.iris.api.v0.IrisApi");
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                MethodHandle getInst = lookup.findStatic(api, "getInstance", MethodType.methodType(api));
                Object inst = getInst.invoke();
                if (inst != null) {
                    irisApiInstance = inst;
                    irisPackInUse = lookup.findVirtual(api, "isShaderPackInUse", MethodType.methodType(boolean.class))
                            .asType(MethodType.methodType(boolean.class, Object.class));
                }
            } catch (Throwable ignored) {
                irisApiInstance = null;
                irisPackInUse = null;
            }
            for (String className : new String[] {"shadersmod.client.Shaders", "net.optifine.shaders.Shaders"}) {
                try {
                    Class<?> cls = Class.forName(className);
                    Field f = cls.getDeclaredField("shaderPackLoaded");
                    f.setAccessible(true);
                    optifineShaderPackLoaded = f;
                    break;
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
