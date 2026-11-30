package com.muoniumplayer.loader.gtnh;

import com.muoniumplayer.MuoniumPlayerClient;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.Mod;
import cpw.mods.fml.common.event.FMLInitializationEvent;
import cpw.mods.fml.common.event.FMLPreInitializationEvent;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;

import java.nio.file.Path;

/**
 * GTNH Forge 1.7.10 入口。
 *
 * <p>纯客户端模组：{@code acceptableRemoteVersions = "*"} 保证连接任意未安装本 Mod 的 GTNH 服务端正常进服；
 * 若被误装在专用服务端上，所有客户端类均隔离在 {@link ClientHooks} 中，服务端加载安全空转不崩溃。</p>
 */
@Mod(
        modid = MuoniumPlayerClient.MOD_ID,
        name = MuoniumPlayerClient.MOD_NAME,
        version = MuoniumPlayerClient.MOD_VERSION,
        acceptableRemoteVersions = "*",
        acceptedMinecraftVersions = "[1.7.10]"
)
public final class MuoniumPlayerForge1710 {

    private Path configDir;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        if (!FMLCommonHandler.instance().getEffectiveSide().isClient()) {
            return;
        }
        this.configDir = event.getModConfigurationDirectory().toPath();
        ClientHooks.preInit();
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (!FMLCommonHandler.instance().getEffectiveSide().isClient()) {
            return;
        }
        ClientHooks.init();
    }

    @Mod.EventHandler
    public void onServerStarting(FMLServerStartingEvent event) {
        if (!FMLCommonHandler.instance().getEffectiveSide().isClient()) {
            return;
        }
        Path dir = this.configDir != null ? this.configDir : Path.of("config");
        ClientHooks.onServerStarting(event, dir);
    }

    @Mod.EventHandler
    public void onServerStopped(FMLServerStoppedEvent event) {
        if (!FMLCommonHandler.instance().getEffectiveSide().isClient()) {
            return;
        }
        ClientHooks.onServerStopped(event);
    }
}
