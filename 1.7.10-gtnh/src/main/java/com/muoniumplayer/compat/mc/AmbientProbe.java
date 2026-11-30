package com.muoniumplayer.compat.mc;

import com.muoniumplayer.core.ncm.music.ambient.EnvSample;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.monster.IMob;
import net.minecraft.entity.passive.EntityAnimal;
import net.minecraft.entity.passive.EntityVillager;
import net.minecraft.init.Blocks;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.BiomeDictionary;

import java.util.List;
import java.util.Locale;

/**
 * 环境智能选曲的 1.7.10 / GTNH 采样器。
 */
public final class AmbientProbe {

    private AmbientProbe() {
    }

    public static AmbientProbe of(Minecraft client) {
        if (client == null || client.thePlayer == null || client.theWorld == null) {
            return null;
        }
        return new AmbientProbe();
    }

    public static EnvSample captureOrNull(Minecraft client) {
        AmbientProbe probe = of(client);
        return probe == null ? null : probe.capture();
    }

    @SuppressWarnings("unchecked")
    public EnvSample capture() {
        EnvSample f = new EnvSample();
        final Minecraft client = Minecraft.getMinecraft();
        if (client == null || client.thePlayer == null || client.theWorld == null) {
            return f;
        }
        final World world = client.theWorld;
        final double feetY = client.thePlayer.boundingBox != null
                ? client.thePlayer.boundingBox.minY
                : (client.thePlayer.posY - client.thePlayer.yOffset);
        final int px = MathHelper.floor_double(client.thePlayer.posX);
        final int py = Math.max(0, Math.min(255, MathHelper.floor_double(feetY)));
        final int pz = MathHelper.floor_double(client.thePlayer.posZ);

        // 1. 维度（-1 下界, 1 末地, 0 主世界及其他维）
        int dimId = world.provider != null ? world.provider.dimensionId : 0;
        String dimName = world.provider != null && world.provider.getDimensionName() != null
                ? world.provider.getDimensionName().toLowerCase(Locale.ROOT) : "";
        if (dimId == -1 || dimName.contains("nether") || dimName.contains("hell")) {
            f.dimension = 1;
        } else if (dimId == 1 || dimName.contains("end")) {
            f.dimension = 2;
        } else {
            f.dimension = 0;
        }

        // 2. 群系标志（Forge BiomeDictionary + 名称兜底，支持 GTNH Biomes O' Plenty / Twilight Forest / Galacticraft）
        try {
            BiomeGenBase biome = world.getBiomeGenForCoords(px, pz);
            if (biome != null) {
                f.biomeForest = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.FOREST)
                        || BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.CONIFEROUS);
                f.biomeOcean = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.OCEAN);
                f.biomeRiver = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.RIVER);
                f.biomeMountain = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.MOUNTAIN)
                        || BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.HILLS);
                f.biomeJungle = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.JUNGLE);
                f.biomeBeach = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.BEACH);
                f.biomePlains = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.PLAINS);
                f.biomeDesert = BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.DESERT)
                        || BiomeDictionary.isBiomeOfType(biome, BiomeDictionary.Type.SANDY);
                if (biome.biomeName != null) {
                    f.biomeKeyPath = biome.biomeName.toLowerCase(Locale.ROOT).replace(' ', '_');
                    if (!f.biomePlains && (f.biomeKeyPath.contains("plains") || f.biomeKeyPath.contains("meadow"))) {
                        f.biomePlains = true;
                    }
                    if (!f.biomeDesert && f.biomeKeyPath.contains("desert")) {
                        f.biomeDesert = true;
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        // 3. 方块线索
        f.blockClue = sniffBlockClue(world, px, py, pz);

        // 4. Y 坐标（脚部）
        f.y = feetY;

        // 5. 光照
        try {
            f.lightLevel = world.getBlockLightValue(px, py, pz);
        } catch (Throwable ignored) {
        }

        // 6-8. 16 格盒内生物计数
        try {
            AxisAlignedBB box = AxisAlignedBB.getBoundingBox(
                    px - 16.0, py - 16.0, pz - 16.0,
                    px + 17.0, py + 17.0, pz + 17.0);
            List<EntityLivingBase> list = world.getEntitiesWithinAABB(EntityLivingBase.class, box);
            for (EntityLivingBase e : list) {
                if (e == null || e == client.thePlayer || !e.isEntityAlive()) {
                    continue;
                }
                if (e instanceof IMob) {
                    f.enemyCount++;
                } else if (e instanceof EntityVillager) {
                    f.villagerCount++;
                } else if (e instanceof EntityAnimal) {
                    f.neutralCount++;
                }
            }
        } catch (Throwable ignored) {
        }

        // 9-11. 天色 + 天气
        try {
            f.skyLightLevel = Math.max(0f, 15f - world.skylightSubtracted);
            f.timeOfDay = Math.floorMod(world.getWorldTime(), 24000L);
            f.raining = world.isRaining();
            f.thundering = world.isThundering();
        } catch (Throwable ignored) {
        }

        // 12. 开阔度
        f.openness = computeOpenness(world, px, py, pz);

        // 13. 血量
        try {
            float maxH = client.thePlayer.getMaxHealth();
            f.healthPct = maxH > 0f ? client.thePlayer.getHealth() / maxH : 1f;
        } catch (Throwable ignored) {
        }

        // 14. 水中
        f.inWater = client.thePlayer.isInWater() || client.thePlayer.isInsideOfMaterial(Material.water);

        // 15. 室内围合判定
        f.inBuilding = computeInBuilding(world, px, py, pz);

        return f;
    }

    private static final int[] SNIFF_DY = {-1, 0, 2, 3};

    private static int sniffBlockClue(World world, int cx, int cy, int cz) {
        for (int dy : SNIFF_DY) {
            int y = cy + dy;
            if (y < 0 || y >= 256) continue;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    Block b;
                    try {
                        b = world.getBlock(cx + dx, y, cz + dz);
                    } catch (Throwable ignored) {
                        continue;
                    }
                    if (b == null || b == Blocks.air) continue;
                    if (b == Blocks.stonebrick || b == Blocks.monster_egg || b == Blocks.end_portal_frame) {
                        return 3; // STRONGHOLD
                    }
                    if (b == Blocks.nether_brick || b == Blocks.nether_brick_fence || b == Blocks.nether_brick_stairs) {
                        return 4; // BASTION / NETHER FORTRESS
                    }
                    if (b == Blocks.crafting_table || b == Blocks.furnace || b == Blocks.lit_furnace
                            || b == Blocks.anvil || b == Blocks.enchanting_table || b == Blocks.brewing_stand) {
                        return 5; // VILLAGE / WORKSHOP
                    }
                    // 兼容 GTNH Et Futurum Requiem 的海晶石/深暗/黑石方块名
                    String unloc = b.getUnlocalizedName();
                    if (unloc != null) {
                        String lower = unloc.toLowerCase(Locale.ROOT);
                        if (lower.contains("sculk")) return 1;
                        if (lower.contains("prismarine") || lower.contains("sea_lantern")) return 2;
                        if (lower.contains("blackstone") || lower.contains("basalt")) return 4;
                    }
                }
            }
        }
        return 0;
    }

    private static float computeOpenness(World world, int cx, int cy, int cz) {
        int total = 0, open = 0;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = 2; dy <= 6; dy++) {
                    total++;
                    int y = cy + dy;
                    if (y >= 256) {
                        open++;
                        continue;
                    }
                    try {
                        Block b = world.getBlock(cx + dx, y, cz + dz);
                        if (b == null || b == Blocks.air || !b.isOpaqueCube()) {
                            open++;
                        }
                    } catch (Throwable ignored) {
                        open++;
                    }
                }
            }
        }
        return total == 0 ? 1f : (float) open / total;
    }

    private static boolean computeInBuilding(World world, int cx, int cy, int cz) {
        int headY = cy + 1;
        if (!blockedWithin(world, cx, headY, cz, 0, 1, 0, 6)) {
            return false;
        }
        int walls = 0;
        if (blockedWithin(world, cx, headY, cz, 0, 0, -1, 5)) walls++;
        if (blockedWithin(world, cx, headY, cz, 0, 0, 1, 5)) walls++;
        if (blockedWithin(world, cx, headY, cz, 1, 0, 0, 5)) walls++;
        if (blockedWithin(world, cx, headY, cz, -1, 0, 0, 5)) walls++;
        return walls >= 3;
    }

    private static boolean blockedWithin(World world, int ox, int oy, int oz,
                                         int sx, int sy, int sz, int maxSteps) {
        for (int i = 1; i <= maxSteps; i++) {
            int x = ox + sx * i;
            int y = oy + sy * i;
            int z = oz + sz * i;
            if (y < 0 || y >= 256) return false;
            try {
                Block b = world.getBlock(x, y, z);
                if (b != null && b.isOpaqueCube()) {
                    return true;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return false;
    }
}
