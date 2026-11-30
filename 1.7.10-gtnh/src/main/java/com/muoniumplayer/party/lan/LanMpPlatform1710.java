package com.muoniumplayer.party.lan;

import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.management.ServerConfigurationManager;
import net.minecraft.util.ChatComponentText;
import yun.shan.mpsync.platform.MpPlatform;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

/**
 * 内嵌一起听房间引擎的 1.7.10 {@link MpPlatform} 实现（替代 1.20.1+ 版的 mojmap {@code LanMpPlatform}）。
 */
public final class LanMpPlatform1710 implements MpPlatform {

    private final MinecraftServer server;
    private final Predicate<EntityPlayerMP> canSend;
    private final BiConsumer<EntityPlayerMP, byte[]> sender;
    private final Queue<Runnable> pendingTasks = new ConcurrentLinkedQueue<>();

    public LanMpPlatform1710(MinecraftServer server,
                             Predicate<EntityPlayerMP> canSend,
                             BiConsumer<EntityPlayerMP, byte[]> sender) {
        this.server = server;
        this.canSend = canSend;
        this.sender = sender;
    }

    /** 在服务端 tick 线程排空跨线程投递的任务。 */
    public void drainTasks() {
        Runnable task;
        while ((task = pendingTasks.poll()) != null) {
            try {
                task.run();
            } catch (Throwable t) {
                LanMpParty.LanLog.warn("[muonium-lan] 服务端调度任务执行失败", t);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private EntityPlayerMP player(UUID uuid) {
        if (server == null || uuid == null) return null;
        ServerConfigurationManager cm = server.getConfigurationManager();
        if (cm == null) return null;
        List<EntityPlayerMP> list = cm.playerEntityList;
        if (list == null) return null;
        for (EntityPlayerMP p : list) {
            if (p != null && uuid.equals(p.getUniqueID())) {
                return p;
            }
        }
        return null;
    }

    @Override
    public String nameOf(UUID uuid) {
        EntityPlayerMP p = player(uuid);
        return p == null ? null : p.getCommandSenderName();
    }

    @Override
    public UUID uuidByName(String name) {
        if (server == null || name == null || name.isBlank()) return null;
        ServerConfigurationManager cm = server.getConfigurationManager();
        if (cm == null) return null;
        EntityPlayerMP p = cm.func_152612_a(name);
        return p == null ? null : p.getUniqueID();
    }

    @Override
    @SuppressWarnings("unchecked")
    public Collection<UUID> onlinePlayers() {
        List<UUID> out = new ArrayList<>();
        if (server == null) return out;
        ServerConfigurationManager cm = server.getConfigurationManager();
        if (cm == null || cm.playerEntityList == null) return out;
        for (EntityPlayerMP p : (List<EntityPlayerMP>) cm.playerEntityList) {
            if (p != null) {
                out.add(p.getUniqueID());
            }
        }
        return out;
    }

    @Override
    public boolean canSend(UUID uuid) {
        EntityPlayerMP p = player(uuid);
        if (p == null) return false;
        try {
            return canSend.test(p);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public void sendRaw(UUID uuid, byte[] payload) {
        EntityPlayerMP p = player(uuid);
        if (p == null || payload == null) return;
        sender.accept(p, payload);
    }

    @Override
    public void chat(UUID uuid, String text) {
        EntityPlayerMP p = player(uuid);
        if (p != null && text != null) {
            p.addChatMessage(new ChatComponentText(text));
        }
    }

    @Override
    public void execute(Runnable task) {
        if (task == null) return;
        if (server == null) {
            task.run();
        } else {
            pendingTasks.add(task);
        }
    }

    @Override
    public void warn(String message, Throwable t) {
        LanMpParty.LanLog.warn(message, t);
    }
}
