package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizons.angelica.dynamiclights.DynamicLights;
import com.gtnewhorizons.angelica.glsm.rt.AtlasHoles;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPUGate;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.init.Blocks;
import net.minecraft.world.IBlockAccess;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

/** Game side of a pack's ray tracing: light emitting blocks, tinted glass, light colours. */
public final class RtBlockLight implements RayTracing.BlockLight {
    public static final RtBlockLight INSTANCE = new RtBlockLight();

    private RtBlockLight() {}

    @Override
    public int pack() {
        return RtPack.mode();
    }

    @Override
    public int at(int x, int y, int z) {
        final WorldClient world = Minecraft.getMinecraft().theWorld;
        if (world == null) return 0;
        final Block block = world.getBlock(x, y, z);
        final int light = Math.max(0, Math.min(15, block.getLightValue(world, x, y, z)));
        return light | (tintsLight(block) ? RayTracing.TINTS_LIGHT : 0);
    }

    // Water stays out, the game already dims the light under it
    private static boolean tintsLight(Block block) {
        final Material material = block.getMaterial();
        return material == Material.ice || material == Material.packedIce || material == Material.glass && !block.isOpaqueCube();
    }

    @Override
    public Object takeGeometry(ChunkBuildOutput output) {
        if (!(output.info instanceof AngelicaBuiltRenderSectionData data)) return null;
        final Object made = data.rtGeometry;
        data.rtGeometry = null;
        return made;
    }

    @Override
    public int[] emitters(ChunkBuildOutput output) {
        return output.info instanceof AngelicaBuiltRenderSectionData data ? data.rtLights : null;
    }

    @Override
    public int[] emitterIds(ChunkBuildOutput output) {
        return output.info instanceof AngelicaBuiltRenderSectionData data ? data.rtLightIds : null;
    }

    @Override
    public boolean emission(float u0, float v0, float u1, float v1, int level, float[] out) {
        return RtAreaEmission.emission(u0, v0, u1, v1, level, out);
    }

    @Override
    public int look(float u, float v) {
        return RtAreaEmission.look(u, v);
    }

    @Override
    public AtlasHoles holes() {
        return RtAreaEmission.holes();
    }

    @Override
    public int listedLevel(int id) {
        return RtPack.lightIds().level(id);
    }

    @Override
    public boolean refreshLightColors() {
        return RtLightColors.refresh();
    }

    @Override
    public void startLightColors() {
        RtLightColors.startBuild();
    }

    @Override
    public int lightColor(int key) {
        return RtLightColors.word(key);
    }

    @Override
    public boolean lightColorsPending() {
        return RtLightColors.pending();
    }

    @Override
    public int dynamicLights(double[] at, int[] looks) {
        return DynamicLights.get().list(at, looks);
    }

    // Whether the vertices carry the light a block gives off where it stands. Without a ray traced pack they keep the block's own value
    static boolean placed() {
        return SDLGPUGate.rayTracing().active() && (RtPack.mode() & RayTracing.PACK_TRACES) != 0 && RayTracing.on(RayTracing.LIGHTS_PLACED_KEY);
    }

    // Many mod lamps only know their light with a position. view: what the mesher reads, never the live world
    static int level(Block block, IBlockAccess view, int x, int y, int z) {
        int level;
        try {
            // a fluid stored in another block would get that block's light
            level = view.getBlock(x, y, z) == block ? block.getLightValue(view, x, y, z) : block.getLightValue();
        } catch (Throwable t) {
            level = block.getLightValue();
        }
        return Math.max(0, Math.min(15, level));
    }

    // Fills data.rtLights and rtLightIds. Chunk builder thread, deferred blocks are read without the world
    public static void survey(AngelicaBuiltRenderSectionData data, IBlockAccess region, int minX, int minY, int minZ, long[] deferred) {
        data.rtLights = null;
        data.rtLightIds = null;
        final int mode = RtPack.mode();
        if (!SDLGPUGate.rayTracing().surveyLights(mode)) return;
        final RtPack.LightIds packIds = RtPack.lightIds();
        final Block multipart = RtMultipart.block();
        IntArrayList found = null;
        IntArrayList ids = null;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    final Block block = region.getBlock(minX + x, minY + y, minZ + z);
                    if (block == Blocks.air) continue;
                    if (block == multipart) {
                        final int light = multipartLight(region, minX + x, minY + y, minZ + z);
                        if (light == 0) continue;
                        if (found == null) {
                            found = new IntArrayList();
                            ids = new IntArrayList();
                        }
                        found.add(x | y << 4 | z << 8 | light);
                        ids.add(packIds.id(block, region, minX + x, minY + y, minZ + z));
                        continue;
                    }
                    final int bit = (y << 8) | (z << 4) | x;
                    final boolean handedOff = deferred != null && (deferred[bit >>> 6] & (1L << bit)) != 0;
                    int level;
                    if (handedOff) {
                        level = block.getLightValue();
                    } else {
                        try {
                            level = block.getLightValue(region, minX + x, minY + y, minZ + z);
                        } catch (Throwable t) {
                            level = block.getLightValue();
                        }
                    }
                    // named as a light by the pack
                    if (level <= 0) level = packIds.extraLevel(block, region, minX + x, minY + y, minZ + z);
                    if (level <= 0) continue;
                    level = Math.min(level, 15);
                    if (!exposed(region, minX + x, minY + y, minZ + z, level)) continue;
                    if (found == null) {
                        found = new IntArrayList();
                        ids = new IntArrayList();
                    }
                    found.add(x | y << 4 | z << 8 | level << 12 | RtLightColors.key(block, region, minX + x, minY + y, minZ + z, handedOff) << 16);
                    ids.add(packIds.id(block, region, minX + x, minY + y, minZ + z));
                }
            }
        }
        if (found == null) return;
        data.rtLights = found.toIntArray();
        data.rtLightIds = ids.toIntArray();
    }

    // level << 12 | colour key << 16 of the brightest part, 0 without. Level 0: the key gives it
    private static int multipartLight(IBlockAccess region, int x, int y, int z) {
        final long part = RtMultipart.light(region, x, y, z);
        if (part == 0) return 0;
        final boolean glow = (part & 16) != 0;
        final int level = glow ? 0 : (int) (part & 15);
        if (!exposed(region, x, y, z, Math.max(level, 1))) return 0;
        // not a microblock, keeps the game's tint
        final Block material = Block.getBlockById((int) (part >>> 32));
        final int key = material == null || material == Blocks.air ? 0 : RtLightColors.keyOf(material, (int) (part >>> 8) & 15, glow);
        if (glow && key == 0) return 0;
        return level << 12 | key << 16;
    }

    private static final int[][] SIDES = { { 1, 0, 0 }, { -1, 0, 0 }, { 0, 1, 0 }, { 0, -1, 0 }, { 0, 0, 1 }, { 0, 0, -1 } };

    // Inside a lava lake: the neighbours already light everything it would
    private static boolean exposed(IBlockAccess region, int x, int y, int z, int level) {
        for (final int[] side : SIDES) {
            final Block block = region.getBlock(x + side[0], y + side[1], z + side[2]);
            if (!block.isOpaqueCube() && Math.min(block.getLightValue(), 15) != level) return true;
        }
        return false;
    }
}
