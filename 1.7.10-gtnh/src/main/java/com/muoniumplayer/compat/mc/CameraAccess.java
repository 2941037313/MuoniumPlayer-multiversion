package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.cine.CineDirector;
import com.muoniumplayer.core.cine.CinePose;
import com.muoniumplayer.core.lyrics3d.WorldLyricsState;
import com.muoniumplayer.core.ncm.music.TransparentMode;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;

/**
 * 3D 世界歌词与世界渲染的 1.7.10 相机访问 shim。
 *
 * <p>严格对齐 1.7.10 {@code EntityRenderer.orientCamera} 坐标语义：
 * <ul>
 *   <li>玩家眼位 {@code d1 = lerp(posY) - (yOffset - 1.62F)}（1.7.10 本地玩家 {@code posY} 含 1.62 眼高）；</li>
 *   <li>第三人称（{@code thirdPersonView == 1 / 2}）执行与原版一致的 8 角近裁面射线回退；</li>
 *   <li>卡点运镜（{@link CineDirector}）激活时直接使用 {@link CinePose} 位姿；</li>
 *   <li>透明模式（{@link TransparentMode}）激活时叠加相机眼位偏移。</li>
 * </ul></p>
 */
public final class CameraAccess implements WorldLyricsState.CameraView {

    private final double camX;
    private final double camY;
    private final double camZ;
    private final double lookX;
    private final double lookY;
    private final double lookZ;
    private final double yawDeg;
    private final double pitchDeg;
    private final float rollDeg;
    private final double fovDeg;
    private final int winWidth;
    private final int winHeight;
    private final float partialTick;

    private CameraAccess(double camX, double camY, double camZ,
                         double yawDeg, double pitchDeg, float rollDeg,
                         double fovDeg, int winWidth, int winHeight, float partialTick) {
        this.camX = camX;
        this.camY = camY;
        this.camZ = camZ;
        this.yawDeg = yawDeg;
        this.pitchDeg = pitchDeg;
        this.rollDeg = rollDeg;
        double yawRad = Math.toRadians(yawDeg);
        double pitchRad = Math.toRadians(pitchDeg);
        double cosPitch = Math.cos(pitchRad);
        this.lookX = -Math.sin(yawRad) * cosPitch;
        this.lookY = -Math.sin(pitchRad);
        this.lookZ = Math.cos(yawRad) * cosPitch;
        this.fovDeg = fovDeg;
        this.winWidth = winWidth;
        this.winHeight = winHeight;
        this.partialTick = partialTick;
    }

    /** 捕获当前帧相机视图；不在世界里时返回 null。 */
    public static CameraAccess capture(float partialTick) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.renderViewEntity == null || mc.entityRenderer == null) {
            return null;
        }
        EntityLivingBase view = mc.renderViewEntity;
        float pt = partialTick;

        double fov = resolveFov(mc, pt);
        int w = Math.max(0, mc.displayWidth);
        int h = Math.max(0, mc.displayHeight);

        if (CineDirector.isActive()) {
            CinePose pose = CineDirector.currentPose(pt);
            if (pose != null && pose.isFinite()) {
                return new CameraAccess(
                        pose.x(), pose.y(), pose.z(),
                        pose.yawDeg(), pose.pitchDeg(), pose.rollDeg(),
                        fov, w, h, pt);
            }
        }

        double eyeX = view.prevPosX + (view.posX - view.prevPosX) * pt;
        double eyeY = view.prevPosY + (view.posY - view.prevPosY) * pt - (view.yOffset - 1.62F);
        double eyeZ = view.prevPosZ + (view.posZ - view.prevPosZ) * pt;
        double yaw = view.prevRotationYaw + (view.rotationYaw - view.prevRotationYaw) * pt;
        double pitch = view.prevRotationPitch + (view.rotationPitch - view.prevRotationPitch) * pt;

        double camX = eyeX;
        double camY = eyeY;
        double camZ = eyeZ;
        double camYaw = yaw;
        double camPitch = pitch;

        int tpv = mc.gameSettings != null ? mc.gameSettings.thirdPersonView : 0;
        if (tpv > 0 && !view.isPlayerSleeping()) {
            double dist = 4.0D;
            float fYaw = (float) yaw;
            float fPitch = (float) pitch;
            if (tpv == 2) {
                fPitch += 180.0F;
            }
            double d3 = (-MathHelper.sin(fYaw / 180.0F * (float) Math.PI)
                    * MathHelper.cos(fPitch / 180.0F * (float) Math.PI)) * dist;
            double d4 = (MathHelper.cos(fYaw / 180.0F * (float) Math.PI)
                    * MathHelper.cos(fPitch / 180.0F * (float) Math.PI)) * dist;
            double d5 = (-MathHelper.sin(fPitch / 180.0F * (float) Math.PI)) * dist;
            for (int k = 0; k < 8; k++) {
                float ox = ((k & 1) * 2 - 1) * 0.1F;
                float oy = (((k >> 1) & 1) * 2 - 1) * 0.1F;
                float oz = (((k >> 2) & 1) * 2 - 1) * 0.1F;
                MovingObjectPosition mop = mc.theWorld.rayTraceBlocks(
                        Vec3.createVectorHelper(eyeX + ox, eyeY + oy, eyeZ + oz),
                        Vec3.createVectorHelper(eyeX - d3 + ox + oz, eyeY - d5 + oy, eyeZ - d4 + oz));
                if (mop != null && mop.hitVec != null) {
                    double hitDist = mop.hitVec.distanceTo(Vec3.createVectorHelper(eyeX, eyeY, eyeZ));
                    if (hitDist < dist) {
                        dist = hitDist;
                    }
                }
            }
            double scale = dist / 4.0D;
            camX = eyeX - d3 * scale;
            camY = eyeY - d5 * scale;
            camZ = eyeZ - d4 * scale;
            if (tpv == 2) {
                camYaw = yaw + 180.0D;
                camPitch = -pitch;
            }
        }

        if (view == mc.thePlayer && view.isEntityAlive() && !view.isPlayerSleeping()
                && TransparentMode.cameraFollows()) {
            float hs = TransparentMode.heightScale();
            if (hs < 1.0F) {
                camY += 1.62D * (hs - 1.0F);
            }
        }

        return new CameraAccess(camX, camY, camZ, camYaw, camPitch, 0f, fov, w, h, pt);
    }

    private static double resolveFov(Minecraft mc, float partialTick) {
        try {
            if (mc.entityRenderer instanceof com.muoniumplayer.mixin.EntityRendererAccessor accessor) {
                float fov = accessor.muonium$invokeGetFOVModifier(partialTick, true);
                if (Float.isFinite(fov) && fov > 1f && fov < 179f) {
                    return fov;
                }
            }
        } catch (Throwable ignored) {
        }
        if (mc.gameSettings != null) {
            float base = mc.gameSettings.fovSetting;
            if (Float.isFinite(base) && base > 1f && base < 179f) {
                return base;
            }
        }
        return 70.0D;
    }

    @Override
    public double eyeX() {
        return camX;
    }

    @Override
    public double eyeY() {
        return camY;
    }

    @Override
    public double eyeZ() {
        return camZ;
    }

    @Override
    public double lookX() {
        return lookX;
    }

    @Override
    public double lookY() {
        return lookY;
    }

    @Override
    public double lookZ() {
        return lookZ;
    }

    @Override
    public double yawDeg() {
        return yawDeg;
    }

    @Override
    public double pitchDeg() {
        return pitchDeg;
    }

    public float rollDeg() {
        return rollDeg;
    }

    @Override
    public double fovDeg() {
        return fovDeg;
    }

    @Override
    public int windowWidth() {
        return winWidth;
    }

    @Override
    public int windowHeight() {
        return winHeight;
    }

    public float partialTick() {
        return partialTick;
    }
}
