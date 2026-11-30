package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.ncm.music.acoustics.SpeakerState;
import com.muoniumplayer.core.ncm.music.acoustics.SpeakerStore;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;

/**
 * 世界声源（「虚拟音箱」）的 1.7.10 放置、移除、持久化与逐 tick 降级判定。
 */
public final class SpeakerManager {

    private static final double REMOVE_RADIUS = 2.5;
    private static final double SURFACE_OFFSET = 0.5;

    private static volatile SpeakerState.Status status = SpeakerState.Status.ACTIVE;
    private static SpeakerState.Status lastAnnounced;

    private SpeakerManager() {
    }

    public static void init() {
        final SpeakerState loaded = SpeakerStore.load();
        if (loaded != null) {
            SpeakerState.set(loaded);
            status = SpeakerState.Status.ACTIVE;
        }
    }

    public static SpeakerState.Status currentStatus() {
        return status;
    }

    public static boolean hasSpeaker() {
        return SpeakerState.active();
    }

    /** 供 {@link ListenerProbe} 在后台采样线程读取。 */
    public static SpeakerState samplingOrigin(World world) {
        final SpeakerState s = SpeakerState.get();
        if (s == null || world == null) {
            return null;
        }
        final Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null) {
            return null;
        }
        if (status != SpeakerState.Status.ACTIVE) {
            return null;
        }
        return s;
    }

    /** 单键智能切换：瞄准已有声源时移除，瞄准方块表面时放置/挪位。 */
    public static void toggle() {
        final Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null || mc.theWorld == null) {
            return;
        }
        final SpeakerState existing = SpeakerState.get();
        if (existing != null) {
            final MovingObjectPosition hit = mc.objectMouseOver;
            if (hit != null && hit.typeOfHit == MovingObjectPosition.MovingObjectType.BLOCK && hit.hitVec != null) {
                double dx = hit.hitVec.xCoord - existing.x();
                double dy = hit.hitVec.yCoord - existing.y();
                double dz = hit.hitVec.zCoord - existing.z();
                if (dx * dx + dy * dy + dz * dz < REMOVE_RADIUS * REMOVE_RADIUS) {
                    remove(mc);
                    return;
                }
            }
        }
        place(mc);
    }

    private static void place(Minecraft mc) {
        final MovingObjectPosition hit = mc.objectMouseOver;
        if (hit == null || hit.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK || hit.hitVec == null) {
            say(mc, "§e[声源] 需要一个落点:准星对准方块表面再按。");
            return;
        }
        double nx = 0, ny = 0, nz = 0;
        switch (hit.sideHit) {
            case 0 -> ny = -1;
            case 1 -> ny = 1;
            case 2 -> nz = -1;
            case 3 -> nz = 1;
            case 4 -> nx = -1;
            case 5 -> nx = 1;
            default -> ny = 1;
        }
        double ax = hit.hitVec.xCoord + nx * SURFACE_OFFSET;
        double ay = hit.hitVec.yCoord + ny * SURFACE_OFFSET;
        double az = hit.hitVec.zCoord + nz * SURFACE_OFFSET;

        final SpeakerState placed = SpeakerState.place(ax, ay, az, dimensionKey(mc.theWorld));
        if (placed == null) {
            say(mc, "§c[声源] 坐标非法,放置失败。");
            return;
        }
        SpeakerState.set(placed);
        status = SpeakerState.Status.ACTIVE;
        lastAnnounced = null;
        SpeakerStore.save(placed);
        say(mc, String.format("§a[声源] 已放置在 (%.1f, %.1f, %.1f)。再按一次(瞄准它)移除,瞄准别处挪位。",
                ax, ay, az));
    }

    private static void remove(Minecraft mc) {
        SpeakerState.set(null);
        status = SpeakerState.Status.ACTIVE;
        lastAnnounced = null;
        SpeakerStore.save(null);
        say(mc, "§a[声源] 已移除,音乐回到随身(玩家即声源)。");
    }

    public static void tick() {
        final Minecraft mc = Minecraft.getMinecraft();
        final SpeakerState s = SpeakerState.get();
        if (s == null) {
            status = SpeakerState.Status.ACTIVE;
            lastAnnounced = null;
            return;
        }
        if (mc == null || mc.thePlayer == null || mc.theWorld == null) {
            return;
        }
        final SpeakerState.Status prev = status;
        if (!dimensionKey(mc.theWorld).equals(s.dimension())) {
            status = SpeakerState.Status.DIMENSION_MISMATCH;
        } else {
            double eyeX = mc.thePlayer.posX;
            double eyeY = mc.thePlayer.posY - (mc.thePlayer.yOffset - 1.62D);
            double eyeZ = mc.thePlayer.posZ;
            final double dist = s.distanceTo(eyeX, eyeY, eyeZ);
            if (dist > SpeakerState.RANGE_METERS) {
                status = SpeakerState.Status.OUT_OF_RANGE;
            } else if (!chunkLoaded(mc.theWorld, s)) {
                status = SpeakerState.Status.CHUNK_UNLOADED;
            } else {
                status = SpeakerState.Status.ACTIVE;
            }
        }
        if (status != prev || (status != SpeakerState.Status.ACTIVE && lastAnnounced != status)) {
            announceStatus(mc, status);
        }
        lastAnnounced = status;
    }

    private static boolean chunkLoaded(World world, SpeakerState s) {
        int cx = MathHelper.floor_double(s.x()) >> 4;
        int cz = MathHelper.floor_double(s.z()) >> 4;
        try {
            return world.getChunkProvider() != null && world.getChunkProvider().chunkExists(cx, cz);
        } catch (Throwable ignored) {
            return true;
        }
    }

    static String dimensionKey(World world) {
        if (world == null || world.provider == null) {
            return "dim:0";
        }
        return "dim:" + world.provider.dimensionId;
    }

    private static void announceStatus(Minecraft mc, SpeakerState.Status st) {
        switch (st) {
            case OUT_OF_RANGE -> say(mc, "§e[声源] 已超出有效范围(" + (int) SpeakerState.RANGE_METERS
                    + " 格),音量淡出;走近自动恢复。");
            case DIMENSION_MISMATCH -> say(mc, "§e[声源] 音箱在其他维度,这里听不到。");
            case CHUNK_UNLOADED -> say(mc, "§e[声源] 音箱所在区块已卸载,声音降级;回到加载范围恢复。");
            case ACTIVE -> say(mc, "§a[声源] 信号恢复。");
        }
    }

    private static void say(Minecraft mc, String text) {
        try {
            if (mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null) {
                mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentText(text));
            }
        } catch (Throwable ignored) {
        }
    }
}
