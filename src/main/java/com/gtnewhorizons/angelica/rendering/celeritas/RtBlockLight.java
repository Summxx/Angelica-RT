package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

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
        return tintsLight(world.getBlock(x, y, z)) ? RayTracing.TINTS_LIGHT : 0;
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
}
