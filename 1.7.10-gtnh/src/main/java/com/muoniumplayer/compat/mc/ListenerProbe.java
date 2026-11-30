package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.ncm.music.acoustics.AcousticRayField;
import com.muoniumplayer.core.ncm.music.acoustics.AcousticsRuntime;
import com.muoniumplayer.core.ncm.music.acoustics.DirectPath;
import com.muoniumplayer.core.ncm.music.acoustics.EnergyField;
import com.muoniumplayer.core.ncm.music.acoustics.ListenerSample;
import com.muoniumplayer.core.ncm.music.acoustics.SpeakerState;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;

/**
 * 场景声学听者环境采样器（GTNH 1.7.10）。
 *
 * <p>在后台工作线程执行 384/1024 条斐波那契球面射线 × 16 弹 DDA 体素投射、直射遮挡与一阶绕射搜索；
 * 访问方块前先查 {@code chunkExists} 避免后台线程触发未加载区块的同步加载。</p>
 */
public final class ListenerProbe implements AcousticsRuntime.ListenerSampler {

    private static final int RAY_COUNT_SETTLED = 1024;
    private static final int RAY_COUNT_MOVING = 384;

    private static final double GOLDEN_ANGLE = 2.399963229728653;
    private static final double STATIONARY_SQ = 0.25;
    private static final int STALE_EVERY = 12;

    private static final int DIFFRACTION_DIRS = 24;
    private static final double DIFFRACTION_SKIN = 0.08;
    private static final double DIFFRACTION_MIN_OFFSET = 0.35;
    private static final double DIFFRACTION_MAX_EXCESS = 8.0;
    private static final double DIFFRACTION_BEND_WEIGHT = 1.5;

    private static GeomStats cachedStats;
    private static double cachedOx, cachedOy, cachedOz;
    private static double cachedEx, cachedEy, cachedEz;
    private static boolean hasCachePos;
    private static World cachedWorld;
    private static int capturesSinceCast;

    private static final double[] ORIGIN = new double[5];

    private final World expectedWorld;

    private ListenerProbe(World world) {
        this.expectedWorld = world;
    }

    @Override
    public Object contextKey() {
        return expectedWorld;
    }

    public static ListenerProbe of(Minecraft client) {
        if (client == null || client.thePlayer == null || client.theWorld == null) {
            return null;
        }
        return new ListenerProbe(client.theWorld);
    }

    @Override
    public ListenerSample capture() {
        final Minecraft client = Minecraft.getMinecraft();
        final World world = client == null ? null : client.theWorld;
        if (world == null || world != expectedWorld || client.thePlayer == null) {
            clearCache();
            return null;
        }

        final double eyeX = client.thePlayer.posX;
        final double eyeY = client.thePlayer.posY - (client.thePlayer.yOffset - 1.62D);
        final double eyeZ = client.thePlayer.posZ;
        final int bx = MathHelper.floor_double(eyeX);
        final int by = Math.max(0, Math.min(255, MathHelper.floor_double(eyeY)));
        final int bz = MathHelper.floor_double(eyeZ);

        final boolean submerged = AcousticsRuntime.wantsSubmersion()
                && client.thePlayer.isInsideOfMaterial(Material.water);
        final boolean openSky = safeChunkLoaded(world, bx, bz) && world.canBlockSeeTheSky(bx, by, bz);

        final float precipitation = AcousticsRuntime.wantsRainfall()
                && safeChunkLoaded(world, bx, bz)
                && world.isRaining()
                && world.canLightningStrikeAt(bx, by, bz)
                ? (world.isThundering() ? 1f : 0.5f)
                : 0f;

        final SpeakerState speaker = SpeakerManager.samplingOrigin(world);
        final double ox = speaker != null ? speaker.x() : eyeX;
        final double oy = speaker != null ? speaker.y() : eyeY;
        final double oz = speaker != null ? speaker.z() : eyeZ;

        final GeomStats stats;
        if (!AcousticsRuntime.wantsEnclosure()) {
            stats = GeomStats.NONE;
            clearCache();
        } else {
            final boolean moved = !hasCachePos
                    || cachedWorld != world
                    || distSq(cachedOx, cachedOy, cachedOz, ox, oy, oz) > STATIONARY_SQ
                    || distSq(cachedEx, cachedEy, cachedEz, eyeX, eyeY, eyeZ) > STATIONARY_SQ;
            capturesSinceCast++;
            if (moved || cachedStats == null || capturesSinceCast >= STALE_EVERY) {
                stats = castField(world, ox, oy, oz, eyeX, eyeY, eyeZ,
                        moved ? RAY_COUNT_MOVING : RAY_COUNT_SETTLED);
                cachedStats = stats;
                cachedOx = ox; cachedOy = oy; cachedOz = oz;
                cachedEx = eyeX; cachedEy = eyeY; cachedEz = eyeZ;
                hasCachePos = true;
                cachedWorld = world;
                capturesSinceCast = 0;
            } else {
                stats = cachedStats;
            }
        }

        final float yawRad = client.thePlayer.rotationYaw * ((float) Math.PI / 180f);
        final float[] pans = computePans(stats, yawRad);

        final boolean hasSource = speaker != null;
        final float directDist;
        final float directOccl;
        final float directPan;
        DiffractionPath diffraction = null;
        float diffractionPan = 0f;
        if (hasSource) {
            directDist = (float) Math.sqrt(distSq(ox, oy, oz, eyeX, eyeY, eyeZ));
            directOccl = directOcclusion(world, ox, oy, oz, eyeX, eyeY, eyeZ);
            directPan = DirectPath.arrivalPan(eyeX - ox, eyeZ - oz, yawRad);
            if (directOccl >= 1.0f) {
                diffraction = findDiffraction(world, ox, oy, oz, eyeX, eyeY, eyeZ);
                if (diffraction != null) {
                    diffractionPan = DirectPath.arrivalPan(
                            eyeX - diffraction.ex, eyeZ - diffraction.ez, yawRad);
                }
            }
        } else {
            directDist = 0f;
            directOccl = 0f;
            directPan = 0f;
        }
        final DiffractionPath diff = diffraction;
        final float diffPan = diffractionPan;

        return new ListenerSample() {
            @Override public boolean submerged() { return submerged; }
            @Override public boolean openSky() { return openSky; }
            @Override public float enclosure() { return stats.enclosure; }
            @Override public float lateEnclosure() { return stats.lateEnclosure; }
            @Override public float escapeFraction() { return stats.escapeFraction; }
            @Override public float precipitation() { return precipitation; }
            @Override public float firstHitMeanMeters() { return stats.firstHitMean; }
            @Override public float bounceSegmentMeanMeters() { return stats.segMean; }
            @Override public float meanReflectivity() { return stats.reflectivity; }
            @Override public float[] bandReflectivities() { return stats.bandRho; }
            @Override public float reachableFraction() { return stats.reachable; }
            @Override public int tapCount() { return stats.tapCount; }
            @Override public float[] tapDelaysSec() { return stats.tapDelays; }
            @Override public float[] tapGains() { return stats.tapGains; }
            @Override public float[] tapHighRatios() { return stats.tapHighRatio; }
            @Override public float[] tapPans() { return pans; }
            @Override public EnergyField bandHistogram() { return stats.histogram; }
            @Override public boolean hasDirectSource() { return hasSource; }
            @Override public float directDistanceMeters() { return directDist; }
            @Override public float directOcclusion() { return directOccl; }
            @Override public float directPan() { return directPan; }
            @Override public boolean hasDiffraction() { return diff != null; }
            @Override public float diffractionPathMeters() { return diff == null ? 0f : (float) diff.pathMeters; }
            @Override public float diffractionExcessMeters() { return diff == null ? 0f : (float) diff.excessMeters; }
            @Override public float diffractionBendDegrees() { return diff == null ? 0f : (float) diff.bendDegrees; }
            @Override public double diffractionEdgeX() { return diff == null ? 0 : diff.ex; }
            @Override public double diffractionEdgeY() { return diff == null ? 0 : diff.ey; }
            @Override public double diffractionEdgeZ() { return diff == null ? 0 : diff.ez; }
            @Override public float diffractionPan() { return diffPan; }
            @Override public double speakerX() { return hasSource ? speaker.x() : 0; }
            @Override public double speakerY() { return hasSource ? speaker.y() : 0; }
            @Override public double speakerZ() { return hasSource ? speaker.z() : 0; }
        };
    }

    @Override
    public double[] originMeters() {
        try {
            final Minecraft client = Minecraft.getMinecraft();
            if (client == null || client.thePlayer == null) {
                return null;
            }
            ORIGIN[0] = client.thePlayer.posX;
            ORIGIN[1] = client.thePlayer.posY - (client.thePlayer.yOffset - 1.62D);
            ORIGIN[2] = client.thePlayer.posZ;
            ORIGIN[3] = Math.toRadians(client.thePlayer.rotationYaw);
            ORIGIN[4] = Math.toRadians(client.thePlayer.rotationPitch);
            return ORIGIN;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void clearCache() {
        cachedStats = null;
        hasCachePos = false;
        cachedWorld = null;
        capturesSinceCast = 0;
    }

    private static double distSq(double ax, double ay, double az, double bx, double by, double bz) {
        double dx = bx - ax, dy = by - ay, dz = bz - az;
        return dx * dx + dy * dy + dz * dz;
    }

    private static boolean safeChunkLoaded(World world, int bx, int bz) {
        return world.getChunkProvider() != null && world.getChunkProvider().chunkExists(bx >> 4, bz >> 4);
    }

    private static final class BlockKey {
        final int x, y, z;

        BlockKey(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        boolean matches(int bx, int by, int bz) {
            return x == bx && y == by && z == bz;
        }
    }

    private static final class GeomStats {
        static final GeomStats NONE = new GeomStats(AcousticRayField.Stats.NONE);

        final float enclosure;
        final float lateEnclosure;
        final float escapeFraction;
        final float firstHitMean;
        final float segMean;
        final float reflectivity;
        final float[] bandRho;
        final float reachable;
        final int tapCount;
        final float[] tapDelays;
        final float[] tapGains;
        final float[] tapHighRatio;
        final float[] tapArrX;
        final float[] tapArrZ;
        final EnergyField histogram;

        GeomStats(AcousticRayField.Stats stats) {
            this.enclosure = stats.enclosure;
            this.lateEnclosure = stats.trapped;
            this.escapeFraction = stats.escape;
            this.firstHitMean = stats.firstHitMean;
            this.segMean = stats.segMean;
            this.reflectivity = stats.reflectivity;
            this.bandRho = stats.bandRho;
            this.reachable = stats.reachable;
            this.tapCount = stats.tapCount;
            this.tapDelays = stats.tapDelays;
            this.tapGains = stats.tapGains;
            this.tapHighRatio = stats.tapHighRatio;
            this.tapArrX = stats.tapArrX;
            this.tapArrZ = stats.tapArrZ;
            this.histogram = stats.histogram;
        }
    }

    private static GeomStats castField(World world,
                                       double ox, double oy, double oz,
                                       double ex, double ey, double ez,
                                       int rayCount) {
        final AcousticRayField.Tracer tracer = new AcousticRayField.Tracer() {
            @Override
            public Object blockKeyAt(double x, double y, double z) {
                return new BlockKey(MathHelper.floor_double(x), MathHelper.floor_double(y), MathHelper.floor_double(z));
            }

            @Override
            public AcousticRayField.Hit cast(double fx, double fy, double fz,
                                             double tx, double ty, double tz, Object ignoreKey) {
                BlockKey ignore = ignoreKey instanceof BlockKey bk ? bk : null;
                return ddaRayCast(world, fx, fy, fz, tx, ty, tz, ignore);
            }

            @Override
            public void reflectivity(Object blockKey, float[] outBands) {
                if (blockKey instanceof BlockKey bk) {
                    ListenerProbe.reflectivity(world, bk.x, bk.y, bk.z, outBands);
                } else {
                    outBands[0] = 0.65f; outBands[1] = 0.65f; outBands[2] = 0.60f;
                }
            }
        };
        return new GeomStats(AcousticRayField.cast(tracer, ox, oy, oz, ex, ey, ez, rayCount));
    }

    private static float[] computePans(GeomStats stats, float yawRad) {
        final float[] pans = new float[stats.tapCount];
        for (int i = 0; i < stats.tapCount; i++) {
            pans[i] = DirectPath.arrivalPan(stats.tapArrX[i], stats.tapArrZ[i], yawRad);
        }
        return pans;
    }

    /**
     * 3D Amanatides-Woo DDA 体素射线投射（1.7.10 后台线程安全）：
     * 逐格前进，遇未加载区块直接 MISS，遇实体方块/流体返回精确碰撞点与面法线。
     */
    private static AcousticRayField.Hit ddaRayCast(World world,
                                                   double fx, double fy, double fz,
                                                   double tx, double ty, double tz,
                                                   BlockKey ignore) {
        double dx = tx - fx, dy = ty - fy, dz = tz - fz;
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq < 1e-12) {
            return null;
        }
        int x = MathHelper.floor_double(fx);
        int y = MathHelper.floor_double(fy);
        int z = MathHelper.floor_double(fz);
        int endX = MathHelper.floor_double(tx);
        int endY = MathHelper.floor_double(ty);
        int endZ = MathHelper.floor_double(tz);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;

        double tMaxX = stepX > 0 ? (x + 1.0 - fx) * tDeltaX : (stepX < 0 ? (fx - x) * tDeltaX : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (y + 1.0 - fy) * tDeltaY : (stepY < 0 ? (fy - y) * tDeltaY : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (z + 1.0 - fz) * tDeltaZ : (stepZ < 0 ? (fz - z) * tDeltaZ : Double.POSITIVE_INFINITY);

        Vec3 fromVec = Vec3.createVectorHelper(fx, fy, fz);
        Vec3 toVec = Vec3.createVectorHelper(tx, ty, tz);

        int nx = 0, ny = 0, nz = 0;
        double tCurrent = 0.0;

        for (int iter = 0; iter < 512; iter++) {
            if (y >= 0 && y < 256 && (ignore == null || !ignore.matches(x, y, z))) {
                if (!safeChunkLoaded(world, x, z)) {
                    return null;
                }
                Block block = world.getBlock(x, y, z);
                if (block != null) {
                    Material mat = block.getMaterial();
                    if (mat != Material.air) {
                        if (mat.isLiquid()) {
                            double hx = fx + dx * tCurrent;
                            double hy = fy + dy * tCurrent;
                            double hz = fz + dz * tCurrent;
                            if (nx == 0 && ny == 0 && nz == 0) {
                                ny = 1;
                            }
                            return new AcousticRayField.Hit(hx, hy, hz, nx, ny, nz, new BlockKey(x, y, z));
                        }
                        if (block.isOpaqueCube() && block.renderAsNormalBlock()) {
                            double hx = fx + dx * tCurrent;
                            double hy = fy + dy * tCurrent;
                            double hz = fz + dz * tCurrent;
                            if (nx == 0 && ny == 0 && nz == 0) {
                                // 起点就在实心块内，按反方向主轴给轴对齐面法线
                                double adx = Math.abs(dx), ady = Math.abs(dy), adz = Math.abs(dz);
                                int fnx = 0, fny = 0, fnz = 0;
                                if (adx >= ady && adx >= adz) {
                                    fnx = dx > 0 ? -1 : 1;
                                } else if (ady >= adz) {
                                    fny = dy > 0 ? -1 : 1;
                                } else {
                                    fnz = dz > 0 ? -1 : 1;
                                }
                                return new AcousticRayField.Hit(hx, hy, hz, fnx, fny, fnz,
                                        new BlockKey(x, y, z));
                            }
                            return new AcousticRayField.Hit(hx, hy, hz, nx, ny, nz, new BlockKey(x, y, z));
                        }
                        AxisAlignedBB bb = block.getCollisionBoundingBoxFromPool(world, x, y, z);
                        if (bb != null) {
                            MovingObjectPosition mop = bb.calculateIntercept(fromVec, toVec);
                            if (mop != null && mop.hitVec != null) {
                                int fnx = 0, fny = 0, fnz = 0;
                                switch (mop.sideHit) {
                                    case 0 -> fny = -1;
                                    case 1 -> fny = 1;
                                    case 2 -> fnz = -1;
                                    case 3 -> fnz = 1;
                                    case 4 -> fnx = -1;
                                    case 5 -> fnx = 1;
                                    default -> fny = 1;
                                }
                                return new AcousticRayField.Hit(
                                        mop.hitVec.xCoord, mop.hitVec.yCoord, mop.hitVec.zCoord,
                                        fnx, fny, fnz, new BlockKey(x, y, z));
                            }
                        }
                    }
                }
            }

            if (x == endX && y == endY && z == endZ) {
                break;
            }
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    tCurrent = tMaxX;
                    x += stepX;
                    tMaxX += tDeltaX;
                    nx = -stepX; ny = 0; nz = 0;
                } else {
                    tCurrent = tMaxZ;
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                    nx = 0; ny = 0; nz = -stepZ;
                }
            } else {
                if (tMaxY < tMaxZ) {
                    tCurrent = tMaxY;
                    y += stepY;
                    tMaxY += tDeltaY;
                    nx = 0; ny = -stepY; nz = 0;
                } else {
                    tCurrent = tMaxZ;
                    z += stepZ;
                    tMaxZ += tDeltaZ;
                    nx = 0; ny = 0; nz = -stepZ;
                }
            }
            if (tCurrent > 1.0) {
                break;
            }
        }
        return null;
    }

    /** 直射遮挡量：实心整块 1.0，非完整碰撞箱 0.15，上限 6.0。 */
    private static float directOcclusion(World world,
                                         double fx, double fy, double fz,
                                         double tx, double ty, double tz) {
        double dx = tx - fx, dy = ty - fy, dz = tz - fz;
        if (dx * dx + dy * dy + dz * dz < 1e-12) {
            return 0f;
        }
        int x = MathHelper.floor_double(fx);
        int y = MathHelper.floor_double(fy);
        int z = MathHelper.floor_double(fz);
        int endX = MathHelper.floor_double(tx);
        int endY = MathHelper.floor_double(ty);
        int endZ = MathHelper.floor_double(tz);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX = stepX > 0 ? (x + 1.0 - fx) * tDeltaX : (stepX < 0 ? (fx - x) * tDeltaX : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (y + 1.0 - fy) * tDeltaY : (stepY < 0 ? (fy - y) * tDeltaY : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (z + 1.0 - fz) * tDeltaZ : (stepZ < 0 ? (fz - z) * tDeltaZ : Double.POSITIVE_INFINITY);

        Vec3 fromVec = Vec3.createVectorHelper(fx, fy, fz);
        Vec3 toVec = Vec3.createVectorHelper(tx, ty, tz);
        double occ = 0.0;

        for (int iter = 0; iter < 256 && occ < 6.0; iter++) {
            if (y >= 0 && y < 256 && safeChunkLoaded(world, x, z)) {
                Block block = world.getBlock(x, y, z);
                if (block != null && block.getMaterial() != Material.air) {
                    if (block.isOpaqueCube() && block.renderAsNormalBlock()) {
                        occ += 1.0;
                    } else {
                        AxisAlignedBB bb = block.getCollisionBoundingBoxFromPool(world, x, y, z);
                        if (bb != null && bb.calculateIntercept(fromVec, toVec) != null) {
                            occ += 0.15;
                        }
                    }
                }
            }
            if (x == endX && y == endY && z == endZ) {
                break;
            }
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) { x += stepX; tMaxX += tDeltaX; }
                else { z += stepZ; tMaxZ += tDeltaZ; }
            } else {
                if (tMaxY < tMaxZ) { y += stepY; tMaxY += tDeltaY; }
                else { z += stepZ; tMaxZ += tDeltaZ; }
            }
        }
        return (float) Math.min(6.0, occ);
    }

    private static final class DiffractionPath {
        final double ex, ey, ez;
        final double pathMeters;
        final double excessMeters;
        final double bendDegrees;

        DiffractionPath(double ex, double ey, double ez,
                        double pathMeters, double excessMeters, double bendDegrees) {
            this.ex = ex; this.ey = ey; this.ez = ez;
            this.pathMeters = pathMeters;
            this.excessMeters = excessMeters;
            this.bendDegrees = bendDegrees;
        }
    }

    private static DiffractionPath findDiffraction(World world,
                                                   double sx, double sy, double sz,
                                                   double earX, double earY, double earZ) {
        double straightLen = Math.sqrt(distSq(sx, sy, sz, earX, earY, earZ));
        if (straightLen < 1e-3) {
            return null;
        }
        BlockKey blocker = firstSolidBlocker(world, sx, sy, sz, earX, earY, earZ);
        if (blocker == null) {
            return null;
        }
        double cx = blocker.x + 0.5, cy = blocker.y + 0.5, cz = blocker.z + 0.5;
        double radius = 0.5 * Math.sqrt(3.0) + DIFFRACTION_SKIN;
        DiffractionPath best = null;
        double bestCost = Double.MAX_VALUE;

        for (int i = 0; i < DIFFRACTION_DIRS; i++) {
            double idx = i + 0.5;
            double lon = GOLDEN_ANGLE * i;
            double lat = Math.asin(idx / DIFFRACTION_DIRS * 2.0 - 1.0);
            double ex = cx + Math.cos(lat) * Math.cos(lon) * radius;
            double ey = cy + Math.sin(lat) * radius;
            double ez = cz + Math.cos(lat) * Math.sin(lon) * radius;

            if (distanceToSegment(ex, ey, ez, sx, sy, sz, earX, earY, earZ) < DIFFRACTION_MIN_OFFSET) {
                continue;
            }
            if (firstSolidBlocker(world, sx, sy, sz, ex, ey, ez) != null
                    || firstSolidBlocker(world, ex, ey, ez, earX, earY, earZ) != null) {
                continue;
            }
            double seg1 = Math.sqrt(distSq(sx, sy, sz, ex, ey, ez));
            double seg2 = Math.sqrt(distSq(ex, ey, ez, earX, earY, earZ));
            double pathLen = seg1 + seg2;
            double excess = Math.max(0.0, pathLen - straightLen);
            if (excess > DIFFRACTION_MAX_EXCESS) {
                continue;
            }
            double bend = bendDegrees(sx, sy, sz, ex, ey, ez, earX, earY, earZ);
            double cost = excess + DIFFRACTION_BEND_WEIGHT * (bend / 180.0);
            if (cost < bestCost) {
                bestCost = cost;
                best = new DiffractionPath(ex, ey, ez, pathLen, excess, bend);
            }
        }
        return best;
    }

    private static BlockKey firstSolidBlocker(World world,
                                              double fx, double fy, double fz,
                                              double tx, double ty, double tz) {
        double dx = tx - fx, dy = ty - fy, dz = tz - fz;
        if (dx * dx + dy * dy + dz * dz < 1e-12) {
            return null;
        }
        int x = MathHelper.floor_double(fx);
        int y = MathHelper.floor_double(fy);
        int z = MathHelper.floor_double(fz);
        int endX = MathHelper.floor_double(tx);
        int endY = MathHelper.floor_double(ty);
        int endZ = MathHelper.floor_double(tz);

        int stepX = dx > 0 ? 1 : (dx < 0 ? -1 : 0);
        int stepY = dy > 0 ? 1 : (dy < 0 ? -1 : 0);
        int stepZ = dz > 0 ? 1 : (dz < 0 ? -1 : 0);
        double tDeltaX = stepX != 0 ? Math.abs(1.0 / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(1.0 / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(1.0 / dz) : Double.POSITIVE_INFINITY;
        double tMaxX = stepX > 0 ? (x + 1.0 - fx) * tDeltaX : (stepX < 0 ? (fx - x) * tDeltaX : Double.POSITIVE_INFINITY);
        double tMaxY = stepY > 0 ? (y + 1.0 - fy) * tDeltaY : (stepY < 0 ? (fy - y) * tDeltaY : Double.POSITIVE_INFINITY);
        double tMaxZ = stepZ > 0 ? (z + 1.0 - fz) * tDeltaZ : (stepZ < 0 ? (fz - z) * tDeltaZ : Double.POSITIVE_INFINITY);

        for (int iter = 0; iter < 256; iter++) {
            if (y >= 0 && y < 256 && safeChunkLoaded(world, x, z)) {
                Block block = world.getBlock(x, y, z);
                if (block != null && block.isOpaqueCube() && block.renderAsNormalBlock()) {
                    return new BlockKey(x, y, z);
                }
            }
            if (x == endX && y == endY && z == endZ) {
                break;
            }
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) { x += stepX; tMaxX += tDeltaX; }
                else { z += stepZ; tMaxZ += tDeltaZ; }
            } else {
                if (tMaxY < tMaxZ) { y += stepY; tMaxY += tDeltaY; }
                else { z += stepZ; tMaxZ += tDeltaZ; }
            }
        }
        return null;
    }

    private static double distanceToSegment(double px, double py, double pz,
                                            double ax, double ay, double az,
                                            double bx, double by, double bz) {
        double abx = bx - ax, aby = by - ay, abz = bz - az;
        double len2 = abx * abx + aby * aby + abz * abz;
        if (len2 < 1e-9) {
            return Math.sqrt(distSq(px, py, pz, ax, ay, az));
        }
        double t = ((px - ax) * abx + (py - ay) * aby + (pz - az) * abz) / len2;
        t = Math.max(0.0, Math.min(1.0, t));
        return Math.sqrt(distSq(px, py, pz, ax + abx * t, ay + aby * t, az + abz * t));
    }

    private static double bendDegrees(double sx, double sy, double sz,
                                      double ex, double ey, double ez,
                                      double earX, double earY, double earZ) {
        double ax = ex - sx, ay = ey - sy, az = ez - sz;
        double bx = earX - ex, by = earY - ey, bz = earZ - ez;
        double la = Math.sqrt(ax * ax + ay * ay + az * az);
        double lb = Math.sqrt(bx * bx + by * by + bz * bz);
        if (la < 1e-6 || lb < 1e-6) {
            return 0.0;
        }
        double cos = Math.max(-1.0, Math.min(1.0, (ax * bx + ay * by + az * bz) / (la * lb)));
        return Math.toDegrees(Math.acos(cos));
    }

    /** 1.7.10 三频带反射率表 {低, 中, 高}：按流体、Material 与 Block.SoundType 分档。 */
    private static void reflectivity(World world, int bx, int by, int bz, float[] outBands) {
        if (by < 0 || by >= 256 || !safeChunkLoaded(world, bx, bz)) {
            outBands[0] = 0.65f; outBands[1] = 0.65f; outBands[2] = 0.60f;
            return;
        }
        Block block = world.getBlock(bx, by, bz);
        if (block == null) {
            outBands[0] = 0.65f; outBands[1] = 0.65f; outBands[2] = 0.60f;
            return;
        }
        Material mat = block.getMaterial();
        if (mat.isLiquid()) {
            outBands[0] = 0.7f; outBands[1] = 0.6f; outBands[2] = 0.5f;
            return;
        }
        Block.SoundType sound = block.stepSound;
        if (sound == Block.soundTypeStone || sound == Block.soundTypePiston || mat == Material.rock) {
            outBands[0] = 1.5f; outBands[1] = 1.5f; outBands[2] = 1.45f;
            return;
        }
        if (sound == Block.soundTypeMetal || sound == Block.soundTypeAnvil || mat == Material.iron || mat == Material.anvil) {
            outBands[0] = 1.25f; outBands[1] = 1.25f; outBands[2] = 1.3f;
            return;
        }
        if (sound == Block.soundTypeGlass || mat == Material.glass || mat == Material.ice || mat == Material.packedIce) {
            outBands[0] = 0.8f; outBands[1] = 0.75f; outBands[2] = 0.75f;
            return;
        }
        if (sound == Block.soundTypeWood || sound == Block.soundTypeLadder || mat == Material.wood) {
            outBands[0] = 0.65f; outBands[1] = 0.6f; outBands[2] = 0.5f;
            return;
        }
        if (sound == Block.soundTypeGravel || sound == Block.soundTypeGrass || mat == Material.grass || mat == Material.ground) {
            outBands[0] = 0.35f; outBands[1] = 0.3f; outBands[2] = 0.2f;
            return;
        }
        if (sound == Block.soundTypeSand || mat == Material.sand) {
            outBands[0] = 0.25f; outBands[1] = 0.2f; outBands[2] = 0.12f;
            return;
        }
        if (sound == Block.soundTypeSnow || mat == Material.snow || mat == Material.craftedSnow) {
            outBands[0] = 0.18f; outBands[1] = 0.15f; outBands[2] = 0.08f;
            return;
        }
        if (sound == Block.soundTypeCloth || mat == Material.cloth || mat == Material.carpet || mat == Material.leaves || mat == Material.sponge) {
            outBands[0] = 0.2f; outBands[1] = 0.1f; outBands[2] = 0.03f;
            return;
        }
        outBands[0] = 0.65f; outBands[1] = 0.65f; outBands[2] = 0.60f;
    }
}
