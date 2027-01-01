package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.rt.RayTracingEngine;
import com.gtnewhorizons.angelica.rendering.RenderingState;
import com.gtnewhorizons.angelica.rendering.celeritas.iris.IrisQuadRelativeChunkVertexType;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPUGate;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import net.coderbot.iris.Iris;
import net.coderbot.iris.gl.uniform.UniformHolder;
import net.coderbot.iris.shaderpack.ShaderPack;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.impl.QuadRelativeChunkVertex;
import org.joml.Vector2i;
import org.joml.Vector3d;
import org.joml.Vector3f;

import static net.coderbot.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

public final class RtPack {
    private static final Vector2i tlas = new Vector2i(), records = new Vector2i();
    private static final Vector3f camera = new Vector3f();

    static {
        // VkRtTerrain reads these bits without seeing the class
        if (QuadRelativeChunkVertex.EXTENSION_SHIFT + IrisQuadRelativeChunkVertexType.LIGHT_SHIFT != RayTracing.PACK_LIGHT_SHIFT
            || QuadRelativeChunkVertex.EXTENSION_SHIFT + IrisQuadRelativeChunkVertexType.BLOCK_ID_SHIFT != RayTracing.PACK_BLOCK_SHIFT
            || IrisQuadRelativeChunkVertexType.LIGHT_BITS != 4 || IrisQuadRelativeChunkVertexType.BLOCK_ID_BITS != 16) {
            Iris.logger.error("The pulled vertex format of shader packs moved its block id or light bits: hit records of ray traced packs hold wrong block ids");
        }
        MinecraftForge.EVENT_BUS.register(new DebugLines());
    }

    private RtPack() {}

    public static int mode() {
        return RayTracing.allowed(requested());
    }

    public static boolean entitiesTraced() {
        return SDLGPUGate.rayTracing().active() && (mode() & RayTracing.PACK_ENTITIES) != 0;
    }

    public static int requested() {
        final ShaderPack pack = Iris.getCurrentPack().orElse(null);
        if (pack == null) return RayTracing.PACK_NONE;
        if (!pack.tracesRays()) return RayTracing.PACK_PLAIN;
        return RayTracing.PACK_TRACES | (pack.tracesGlass() ? RayTracing.PACK_GLASS | RayTracing.PACK_CUTOUT_ONCE : 0)
            | (pack.tracesEntities() ? RayTracing.PACK_ENTITIES : 0);
    }

    public static void addUniforms(UniformHolder uniforms) {
        final RayTracingEngine rt = SDLGPUGate.rayTracing();
        uniforms
            .uniform2i(PER_FRAME, "angelica_rtTlas", () -> address(tlas, rt.packTlas()))
            .uniform2i(PER_FRAME, "angelica_rtRecords", () -> address(records, rt.packRecords()))
            .uniform3f(PER_FRAME, "angelica_rtCamera", () -> {
                final Vector3d position = RenderingState.INSTANCE.getCameraPosition();
                return camera.set((float) (position.x - rt.packOriginX()), (float) position.y, (float) (position.z - rt.packOriginZ()));
            })
            .uniform1i(PER_FRAME, "angelica_dimension", () -> {
                final WorldClient world = Minecraft.getMinecraft().theWorld;
                return world == null ? 0 : world.provider.dimensionId;
            });
    }

    public static final class DebugLines {
        @SubscribeEvent
        public void onText(RenderGameOverlayEvent.Text event) {
            if (Minecraft.getMinecraft().gameSettings.showDebugInfo) SDLGPUGate.rayTracing().debugLines(event.right);
        }
    }

    private static Vector2i address(Vector2i out, long address) {
        return out.set((int) address, (int) (address >>> 32));
    }

    public static void reloadTerrainIfAsked() {
        final Minecraft mc = Minecraft.getMinecraft();
        if (SDLGPUGate.rayTracing().takeTerrainReload() && mc.theWorld != null && mc.renderGlobal != null) mc.renderGlobal.loadRenderers();
    }
}
