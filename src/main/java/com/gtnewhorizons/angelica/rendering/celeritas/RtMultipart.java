package com.gtnewhorizons.angelica.rendering.celeritas;

import net.minecraft.block.Block;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.IBlockAccess;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.util.ForgeDirection;
import org.apache.logging.log4j.LogManager;

import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/** Light of ForgeMultipart blocks, the game doesn't give it for every microblock. */
final class RtMultipart {
    private static final int Y = 64;
    private static volatile boolean resolved;
    private static Block multipart;
    private static Class<?> tileClass, microClass, materialClass;
    private static Method partList, partLight, material, materialBlock, materialMeta;
    // by id << 4 | meta
    private static final ConcurrentHashMap<Integer, Integer> placed = new ConcurrentHashMap<>();

    private RtMultipart() {}

    // Null without ForgeMultipart
    static Block block() {
        if (!resolved) resolve();
        return multipart;
    }

    private static synchronized void resolve() {
        if (resolved) return;
        try {
            final Object found = Block.blockRegistry.getObject("ForgeMultipart:block");
            if (found instanceof Block b && b != Blocks.air && b.getClass().getName().equals("codechicken.multipart.BlockMultipart")) {
                final ClassLoader loader = b.getClass().getClassLoader();
                tileClass = Class.forName("codechicken.multipart.TileMultipart", false, loader);
                microClass = Class.forName("codechicken.microblock.Microblock", false, loader);
                materialClass = Class.forName("codechicken.microblock.BlockMicroMaterial", false, loader);
                partList = tileClass.getMethod("jPartList");
                partLight = Class.forName("codechicken.multipart.TMultiPart", false, loader).getMethod("getLightValue");
                material = microClass.getMethod("getIMaterial");
                materialBlock = materialClass.getMethod("block");
                materialMeta = materialClass.getMethod("meta");
                multipart = b;
            }
        } catch (Throwable t) {
            multipart = null;
            LogManager.getLogger("Angelica-VKRT").warn("lights: ForgeMultipart parts left out: {}", t.toString());
        }
        resolved = true;
    }

    // level | glow << 4 | meta << 8 | block id << 32 of the brightest part, 0 without
    static long light(IBlockAccess region, int x, int y, int z) {
        final TileEntity tile = region.getTileEntity(x, y, z);
        if (tile == null || !tileClass.isInstance(tile)) return 0;
        try {
            long best = 0;
            int bestRank = 0;
            for (final Object part : (List<?>) partList.invoke(tile)) {
                int level = Math.min((Integer) partLight.invoke(part), 15);
                Block block = null;
                int meta = 0;
                if (microClass.isInstance(part)) {
                    final Object m = material.invoke(part);
                    if (materialClass.isInstance(m)) {
                        block = (Block) materialBlock.invoke(m);
                        meta = (Integer) materialMeta.invoke(m) & 15;
                    }
                }
                boolean glow = false;
                if (level <= 0) {
                    if (block == null) continue;
                    level = placedLight(block, meta);
                    glow = level <= 0;
                }
                final int rank = glow ? 1 : 16 + level;
                if (rank <= bestRank) continue;
                bestRank = rank;
                final int id = block == null ? 0 : Block.getIdFromBlock(block);
                best = (glow ? 1 << 4 : level) | meta << 8 | (long) id << 32;
            }
            return best;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int placedLight(Block block, int meta) {
        final int key = Block.getIdFromBlock(block) << 4 | meta;
        final Integer known = placed.get(key);
        if (known != null) return known;
        int level;
        try {
            level = Math.max(0, Math.min(15, block.getLightValue(new Alone(block, meta), 0, Y, 0)));
        } catch (Throwable t) {
            level = 0;
        }
        placed.put(key, level);
        return level;
    }

    // One block with air around it
    private record Alone(Block block, int meta) implements IBlockAccess {
        private boolean at(int x, int y, int z) {
            return x == 0 && y == Y && z == 0;
        }

        @Override
        public Block getBlock(int x, int y, int z) {
            return at(x, y, z) ? block : Blocks.air;
        }

        @Override
        public TileEntity getTileEntity(int x, int y, int z) {
            return null;
        }

        @Override
        public int getLightBrightnessForSkyBlocks(int x, int y, int z, int min) {
            return 0;
        }

        @Override
        public int getBlockMetadata(int x, int y, int z) {
            return at(x, y, z) ? meta : 0;
        }

        @Override
        public int isBlockProvidingPowerTo(int x, int y, int z, int side) {
            return 0;
        }

        @Override
        public boolean isAirBlock(int x, int y, int z) {
            return !at(x, y, z);
        }

        @Override
        public BiomeGenBase getBiomeGenForCoords(int x, int z) {
            return BiomeGenBase.plains;
        }

        @Override
        public int getHeight() {
            return 256;
        }

        @Override
        public boolean extendedLevelsInChunkCache() {
            return false;
        }

        @Override
        public boolean isSideSolid(int x, int y, int z, ForgeDirection side, boolean def) {
            return def;
        }
    }
}
