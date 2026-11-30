package com.muoniumplayer.party.net;

import com.muoniumplayer.party.MpHost;
import com.muoniumplayer.party.MpPartyClient;
import com.muoniumplayer.party.MpProto;
import com.muoniumplayer.party.lan.LanMpParty;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.network.FMLEventChannel;
import cpw.mods.fml.common.network.FMLNetworkEvent;
import cpw.mods.fml.common.network.NetworkRegistry;
import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.network.NetHandlerPlayServer;
import net.minecraft.network.play.client.C17PacketCustomPayload;
import net.minecraft.util.ChatComponentText;

import java.util.UUID;
import java.util.function.BiConsumer;

/**
 * 一起听（Listen Together / mpsync）通道的 GTNH Forge 1.7.10 实现。
 *
 * <p>通道名 {@code "mpsync:c2s"} / {@code "mpsync:s2c"}（10 字符，满足 1.7.10 20 字符上限），
 * 使用 {@link FMLEventChannel} 与原版 {@link C17PacketCustomPayload} 收发裸字节，
 * 与 mpsync 服务端及其他版本客户端逐字节兼容。</p>
 */
public final class MpNetForge1710 implements MpHost {

    public static final String C2S_CHANNEL = MpProto.NAMESPACE + ":" + MpProto.C2S_PATH;
    public static final String S2C_CHANNEL = MpProto.NAMESPACE + ":" + MpProto.S2C_PATH;

    private static final MpNetForge1710 INSTANCE = new MpNetForge1710();

    private static FMLEventChannel c2sChannel;
    private static FMLEventChannel s2cChannel;
    private static volatile BiConsumer<EntityPlayerMP, byte[]> serverC2sSink;

    private MpNetForge1710() {
    }

    public static void register() {
        c2sChannel = NetworkRegistry.INSTANCE.newEventDrivenChannel(C2S_CHANNEL);
        s2cChannel = NetworkRegistry.INSTANCE.newEventDrivenChannel(S2C_CHANNEL);

        c2sChannel.register(new ServerPacketListener());
        s2cChannel.register(new ClientPacketListener());
        FMLCommonHandler.instance().bus().register(new ConnectionLifecycleListener());

        MpPartyClient.bind(com.muoniumplayer.party.direct.MpHostRouter.wrap(INSTANCE));
    }

    public static void setServerListener(BiConsumer<EntityPlayerMP, byte[]> sink) {
        serverC2sSink = sink;
    }

    public static final class ClientPacketListener {
        @SubscribeEvent
        public void onClientPacket(FMLNetworkEvent.ClientCustomPacketEvent event) {
            if (event.packet == null) return;
            ByteBuf buf = event.packet.payload();
            if (buf == null) return;
            int len = Math.min(buf.readableBytes(), MpProto.MAX_FRAME);
            if (len <= 0) return;
            byte[] data = new byte[len];
            buf.readBytes(data);
            MpPartyClient.onFrame(data);
        }
    }

    public static final class ServerPacketListener {
        @SubscribeEvent
        public void onServerPacket(FMLNetworkEvent.ServerCustomPacketEvent event) {
            BiConsumer<EntityPlayerMP, byte[]> sink = serverC2sSink;
            if (sink == null || event.packet == null) return;
            if (!(event.handler instanceof NetHandlerPlayServer serverHandler)) return;
            EntityPlayerMP sender = serverHandler.playerEntity;
            if (sender == null) return;
            ByteBuf buf = event.packet.payload();
            if (buf == null) return;
            int len = Math.min(buf.readableBytes(), MpProto.MAX_FRAME);
            if (len <= 0) return;
            byte[] data = new byte[len];
            buf.readBytes(data);
            sink.accept(sender, data);
        }
    }

    public static final class ConnectionLifecycleListener {
        @SubscribeEvent
        public void onConnected(FMLNetworkEvent.ClientConnectedToServerEvent event) {
            MpPartyClient.onWorldJoin();
        }

        @SubscribeEvent
        public void onDisconnected(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
            MpPartyClient.onDisconnect();
        }
    }

    @Override
    public boolean canSend() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.getNetHandler() == null) {
            return false;
        }
        // 集成服务端内嵌 LAN 引擎活跃时立即可用；远程服靠 MpPartyClient 无条件 hello 试探确认
        return LanMpParty.isActive();
    }

    @Override
    public void send(byte[] frame) {
        if (frame == null) return;
        Minecraft mc = Minecraft.getMinecraft();
        NetHandlerPlayClient net = mc == null ? null : mc.getNetHandler();
        if (net == null) return;
        net.addToSendQueue(new C17PacketCustomPayload(C2S_CHANNEL, frame));
    }

    @Override
    public UUID selfUuid() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc == null || mc.thePlayer == null ? null : mc.thePlayer.getUniqueID();
    }

    @Override
    public String selfName() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc == null || mc.thePlayer == null ? null : mc.thePlayer.getCommandSenderName();
    }

    @Override
    public void chat(String message) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null && message != null) {
            mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentText(message));
        }
    }
}
