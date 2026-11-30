package com.muoniumplayer.party.lan;

import com.muoniumplayer.party.net.MpNetForge1710;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.event.FMLServerStartingEvent;
import cpw.mods.fml.common.event.FMLServerStoppedEvent;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.PlayerEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.play.server.S3FPacketCustomPayload;
import net.minecraft.server.MinecraftServer;

import java.nio.file.Path;

/**
 * 内嵌一起听房间引擎在 GTNH Forge 1.7.10 上的生命周期与网络桥接。
 */
public final class LanNetForge1710 {

    private static volatile LanMpPlatform1710 currentPlatform;

    private LanNetForge1710() {
    }

    public static void register() {
        MpNetForge1710.setServerListener(LanNetForge1710::onC2s);
        FMLCommonHandler.instance().bus().register(new ServerEvents());
    }

    private static void onC2s(EntityPlayerMP sender, byte[] data) {
        LanMpParty.onC2sFrame(sender.getUniqueID(), data);
    }

    public static void onServerStarting(FMLServerStartingEvent event, Path configDir) {
        MinecraftServer server = event.getServer();
        LanMpPlatform1710 platform = new LanMpPlatform1710(
                server,
                p -> p != null && p.playerNetServerHandler != null,
                LanNetForge1710::sendS2c);
        currentPlatform = platform;
        LanMpParty.onServerStarting(isIntegrated(server), platform, configDir.resolve("muonium"));
    }

    public static void onServerStopped(FMLServerStoppedEvent event) {
        currentPlatform = null;
        LanMpParty.onServerStopped();
    }

    public static final class ServerEvents {
        @SubscribeEvent
        public void onPlayerLoggedIn(PlayerEvent.PlayerLoggedInEvent event) {
            if (event.player instanceof EntityPlayerMP sp) {
                LanMpParty.onPlayerJoin(sp.getUniqueID());
            }
        }

        @SubscribeEvent
        public void onPlayerLoggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
            if (event.player instanceof EntityPlayerMP sp) {
                LanMpParty.onPlayerQuit(sp.getUniqueID());
            }
        }

        @SubscribeEvent
        public void onServerTick(TickEvent.ServerTickEvent event) {
            if (event.phase == TickEvent.Phase.START) {
                LanMpPlatform1710 p = currentPlatform;
                if (p != null) {
                    p.drainTasks();
                }
            } else if (event.phase == TickEvent.Phase.END) {
                LanMpParty.tick();
            }
        }
    }

    private static boolean isIntegrated(MinecraftServer server) {
        try {
            return server != null && !server.isDedicatedServer()
                    && server == Minecraft.getMinecraft().getIntegratedServer();
        } catch (Throwable t) {
            LanMpParty.LanLog.warn("[muonium-lan] 判定集成服务端失败，引擎不激活", t);
            return false;
        }
    }

    private static void sendS2c(EntityPlayerMP p, byte[] payload) {
        try {
            if (p != null && p.playerNetServerHandler != null) {
                p.playerNetServerHandler.sendPacket(
                        new S3FPacketCustomPayload(MpNetForge1710.S2C_CHANNEL, payload));
            }
        } catch (Throwable t) {
            LanMpParty.LanLog.warn("[muonium-lan] S2C 发送失败", t);
        }
    }
}
