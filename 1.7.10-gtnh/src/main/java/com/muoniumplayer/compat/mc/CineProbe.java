package com.muoniumplayer.compat.mc;

import com.muoniumplayer.compat.lwjgl2.Display;
import com.muoniumplayer.core.cine.CineDirector;
import com.muoniumplayer.core.cine.CineDirector.MobSample;
import com.muoniumplayer.core.cine.CineDirector.Vec3Holder;
import com.muoniumplayer.core.cine.CineInput;
import com.muoniumplayer.core.cine.CineSettings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityClientPlayerMP;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLiving;
import net.minecraft.entity.monster.IMob;
import net.minecraft.entity.passive.EntityBat;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeGenBase;

import java.util.List;
import java.util.Locale;

/** 1.7.10 / GTNH 的卡点运镜主线程场景快照与相机/HUD 归还桥。 */
public final class CineProbe implements CineDirector.SceneProbe {

    private static final CineInput INPUT = new CineInput();
    private static EntityClientPlayerMP hurtPlayer;
    private static int lastHurtTime;
    private static int previousThirdPerson = -1;
    private static boolean owned;
    private static boolean hudOverridden;

    private final Minecraft mc;
    private final EntityClientPlayerMP player;
    private final World world;
    private final Object screen;
    private final boolean input;
    private final boolean hurt;
    private final boolean skyVisible;
    private final int dimensionKind;
    private final String biomeKey;
    private final long timeOfDay;

    private CineProbe(Minecraft mc) {
        this.mc = mc;
        this.player = mc.thePlayer;
        this.world = mc.theWorld;
        this.screen = mc.currentScreen;
        if (world != null && player != null) {
            int bx = MathHelper.floor_double(player.posX);
            int by = Math.max(0, Math.min(255, MathHelper.floor_double(playerEyeY())));
            int bz = MathHelper.floor_double(player.posZ);
            this.skyVisible = world.canBlockSeeTheSky(bx, by, bz);
            int dimId = world.provider != null ? world.provider.dimensionId : 0;
            this.dimensionKind = dimId == -1 ? 1 : (dimId == 1 ? 2 : (dimId == 0 ? 0 : 3));
            BiomeGenBase b = world.getBiomeGenForCoords(bx, bz);
            this.biomeKey = (b != null && b.biomeName != null)
                    ? b.biomeName.toLowerCase(Locale.ROOT).replace(' ', '_') : "";
            this.timeOfDay = Math.floorMod(world.getWorldTime(), 24000L);
        } else {
            this.skyVisible = false;
            this.dimensionKind = -1;
            this.biomeKey = "";
            this.timeOfDay = 0L;
        }
        boolean held = mc.gameSettings != null && (
                mc.gameSettings.keyBindForward.getIsKeyPressed()
                || mc.gameSettings.keyBindBack.getIsKeyPressed()
                || mc.gameSettings.keyBindLeft.getIsKeyPressed()
                || mc.gameSettings.keyBindRight.getIsKeyPressed()
                || mc.gameSettings.keyBindJump.getIsKeyPressed());
        this.input = INPUT.consume(Display.isActive(), held);
        int hurtTime = player == null ? 0 : player.hurtTime;
        this.hurt = hurtPlayer == player && hurtTime > lastHurtTime;
        hurtPlayer = player;
        lastHurtTime = hurtTime;
    }

    public static CineProbe of(Minecraft mc) {
        return new CineProbe(mc);
    }

    public static void onKey(int key, int action) {
        INPUT.key(key, action);
    }

    public static void onButton(int button, int action) {
        INPUT.button(button, action);
    }

    public static void onScroll(double x, double y) {
        INPUT.scroll(x, y);
    }

    public static void onMove(double x, double y) {
        INPUT.move(x, y);
    }

    public static void onRelativeMove(double dx, double dy) {
        INPUT.relativeMove(dx, dy);
    }

    public static void sync() {
        if (CineDirector.isActive()) {
            if (!owned) {
                entered();
            }
        } else if (owned) {
            left();
        }
    }

    public static void entered() {
        if (owned) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null || mc.gameSettings == null) return;
        previousThirdPerson = mc.gameSettings.thirdPersonView;
        owned = true;
        mc.gameSettings.thirdPersonView = 1; // THIRD_PERSON_BACK
        if (CineSettings.hideHud() && !mc.gameSettings.hideGUI) {
            hudOverridden = true;
            mc.gameSettings.hideGUI = true;
        }
    }

    public static void left() {
        if (!owned) return;
        Minecraft mc = Minecraft.getMinecraft();
        try {
            if (mc != null && mc.gameSettings != null) {
                if (previousThirdPerson >= 0 && mc.gameSettings.thirdPersonView == 1) {
                    mc.gameSettings.thirdPersonView = previousThirdPerson;
                }
                if (hudOverridden && mc.gameSettings.hideGUI) {
                    mc.gameSettings.hideGUI = false;
                }
            }
        } finally {
            previousThirdPerson = -1;
            owned = false;
            hudOverridden = false;
        }
    }

    @Override
    public Object worldIdentity() {
        return world;
    }

    @Override
    public Object playerIdentity() {
        return player;
    }

    @Override
    public double playerX() {
        return player == null ? Double.NaN : player.posX;
    }

    @Override
    public double playerY() {
        if (player == null) return Double.NaN;
        return player.boundingBox != null ? player.boundingBox.minY : (player.posY - player.yOffset);
    }

    @Override
    public double playerZ() {
        return player == null ? Double.NaN : player.posZ;
    }

    @Override
    public double playerEyeY() {
        return player == null ? Double.NaN : (player.posY - (player.yOffset - 1.62D));
    }

    @Override
    public float playerYaw() {
        return player == null ? 0f : player.rotationYaw;
    }

    @Override
    public float playerPitch() {
        return player == null ? 0f : player.rotationPitch;
    }

    @Override
    public Object openScreen() {
        return screen;
    }

    @Override
    public boolean hurtThisTick() {
        return hurt;
    }

    @Override
    public boolean inputThisTick() {
        return input;
    }

    @Override
    public boolean skyVisible() {
        return skyVisible;
    }

    @Override
    public int dimensionKind() {
        return dimensionKind;
    }

    @Override
    public String biomeKey() {
        return biomeKey;
    }

    @Override
    public long timeOfDay() {
        return timeOfDay;
    }

    @Override
    public boolean playerAlive() {
        return player != null && world != null && player.isEntityAlive()
                && mc.renderViewEntity == player && !mc.isGamePaused();
    }

    @Override
    public Vec3Holder clipCamera(double fromX, double fromY, double fromZ,
                                 double toX, double toY, double toZ) {
        if (world == null) return new Vec3Holder(fromX, fromY, fromZ);
        double dx = toX - fromX, dy = toY - fromY, dz = toZ - fromZ;
        double length = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (!Double.isFinite(length)) throw new IllegalArgumentException("非有限运镜射线");
        if (length < 1.0e-5d) return new Vec3Holder(fromX, fromY, fromZ);
        double fraction = 1d;
        for (int i = -1; i < 8; i++) {
            double ox = i < 0 ? 0d : ((i & 1) == 0 ? -0.1d : 0.1d);
            double oy = i < 0 ? 0d : ((i & 2) == 0 ? -0.1d : 0.1d);
            double oz = i < 0 ? 0d : ((i & 4) == 0 ? -0.1d : 0.1d);
            Vec3 from = Vec3.createVectorHelper(fromX + ox, fromY + oy, fromZ + oz);
            Vec3 to = Vec3.createVectorHelper(toX + ox, toY + oy, toZ + oz);
            MovingObjectPosition hit = world.rayTraceBlocks(from, to, false);
            if (hit == null || hit.typeOfHit == MovingObjectPosition.MovingObjectType.MISS || hit.hitVec == null) {
                continue;
            }
            double t = ((hit.hitVec.xCoord - from.xCoord) * dx
                    + (hit.hitVec.yCoord - from.yCoord) * dy
                    + (hit.hitVec.zCoord - from.zCoord) * dz)
                    / (length * length) - 0.25d / length;
            fraction = Math.max(0d, Math.min(fraction, t));
        }
        return new Vec3Holder(fromX + dx * fraction, fromY + dy * fraction, fromZ + dz * fraction);
    }

    @Override
    @SuppressWarnings("unchecked")
    public MobSample nearestMovingMob(double rangeBlocks) {
        if (player == null || world == null || player.boundingBox == null) return null;
        AxisAlignedBB box = player.boundingBox.expand(rangeBlocks, Math.max(8d, rangeBlocks * 0.6d), rangeBlocks);
        EntityLiving best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        double eyeY = playerEyeY();
        List<EntityLiving> mobs = world.getEntitiesWithinAABB(EntityLiving.class, box);
        for (EntityLiving mob : mobs) {
            if (!isAllowedMob(mob, rangeBlocks)) continue;
            double dx = mob.posX - mob.prevPosX;
            double dy = mob.posY - mob.prevPosY;
            double dz = mob.posZ - mob.prevPosZ;
            double motionSq = mob.motionX * mob.motionX + mob.motionY * mob.motionY + mob.motionZ * mob.motionZ;
            double movement = Math.max(dx * dx + dy * dy + dz * dz, motionSq);
            if (movement < 4.0e-4d) continue;
            MovingObjectPosition sight = world.rayTraceBlocks(
                    Vec3.createVectorHelper(player.posX, eyeY, player.posZ),
                    Vec3.createVectorHelper(mob.posX, mob.posY + mob.height * 0.55d, mob.posZ),
                    false);
            if (sight != null && sight.typeOfHit != MovingObjectPosition.MovingObjectType.MISS) continue;
            double score = movement * 600d - mob.getDistanceSqToEntity(player) / (rangeBlocks * rangeBlocks);
            if (score > bestScore) {
                bestScore = score;
                best = mob;
            }
        }
        return best == null ? null : sample(best);
    }

    @Override
    public MobSample trackedMob(int entityId, double rangeBlocks) {
        if (player == null || world == null) return null;
        Entity entity = world.getEntityByID(entityId);
        return entity instanceof EntityLiving mob && isAllowedMob(mob, rangeBlocks) ? sample(mob) : null;
    }

    private static MobSample sample(EntityLiving mob) {
        return new MobSample(mob.getEntityId(), mob.prevPosX, mob.prevPosY, mob.prevPosZ,
                mob.posX, mob.posY, mob.posZ, mob.height);
    }

    private boolean isAllowedMob(EntityLiving mob, double range) {
        if (mob == null || !mob.isEntityAlive() || mob.isDead || mob.isInvisible()
                || mob.getDistanceSqToEntity(player) > range * range) {
            return false;
        }
        if (CineSettings.excludeHostileMobs() && mob instanceof IMob) return false;
        return !CineSettings.excludeBats() || !(mob instanceof EntityBat);
    }
}
