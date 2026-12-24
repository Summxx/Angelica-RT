package com.gtnewhorizons.angelica.rendering.celeritas;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.rt.RayTracingEngine;
import com.gtnewhorizons.angelica.rendering.RenderingState;
import com.gtnewhorizons.angelica.rendering.celeritas.iris.IrisQuadRelativeChunkVertexType;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPUGate;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.coderbot.iris.Iris;
import net.coderbot.iris.block_rendering.BlockMaterialMapping;
import net.coderbot.iris.block_rendering.BlockRenderingSettings;
import net.coderbot.iris.gl.uniform.UniformHolder;
import net.coderbot.iris.shaderpack.ShaderPack;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.world.IBlockAccess;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.impl.QuadRelativeChunkVertex;
import org.joml.Vector2i;
import org.joml.Vector3d;
import org.joml.Vector3f;
import org.joml.Vector3i;
import org.joml.Vector4f;

import static net.coderbot.iris.gl.uniform.UniformUpdateFrequency.PER_FRAME;

/** What a shader pack with angelica.rt=true gets, see docs/ray-tracing.md. */
public final class RtPack {
    private static final Vector2i tlas = new Vector2i(), records = new Vector2i(), lights = new Vector2i(), lightCells = new Vector2i(),
        lightIds = new Vector2i(), areaLights = new Vector2i(), areaCells = new Vector2i(), areaIndices = new Vector2i(),
        areaAggregates = new Vector2i(), bounce = new Vector2i(), stored = new Vector2i(), dynamicLights = new Vector2i();
    private static final Vector4f areaGrid = new Vector4f();
    private static final Vector3i areaGridSize = new Vector3i();
    private static volatile LightIds packLightIds;
    private static final Vector3f camera = new Vector3f();
    private static final Vector4f lightGrid = new Vector4f();
    private static final Vector3i lightGridSize = new Vector3i();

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

    // What draws the world, with what the player allows
    public static int mode() {
        return RayTracing.allowed(requested());
    }

    // The pack can trace the shadows of entities, the round ones go
    public static boolean entitiesTraced() {
        return SDLGPUGate.rayTracing().active() && (mode() & RayTracing.PACK_ENTITIES) != 0;
    }

    // The pack lights the world with the moving lights itself
    public static boolean dynamicLightsTraced() {
        return SDLGPUGate.rayTracing().active() && (mode() & RayTracing.PACK_DYNAMIC) != 0;
    }

    // What the pack asks for
    public static int requested() {
        final ShaderPack pack = Iris.getCurrentPack().orElse(null);
        if (pack == null) return RayTracing.PACK_NONE;
        if (!pack.tracesRays()) return RayTracing.PACK_PLAIN;
        return RayTracing.PACK_TRACES | (pack.tracesLights() ? RayTracing.PACK_LIGHTS : 0) | (pack.tracesGlass() ? RayTracing.PACK_GLASS | RayTracing.PACK_CUTOUT_ONCE : 0)
            | (pack.tracesEntities() ? RayTracing.PACK_ENTITIES : 0) | (pack.tracesAreaLights() ? RayTracing.PACK_AREA : 0)
            | (pack.tracesAreaLights() && pack.tracesBounceLight() ? RayTracing.PACK_BOUNCE : 0)
            | (pack.tracesAreaLights() && pack.tracesStoredLight() ? RayTracing.PACK_STORED : 0)
            | (pack.tracesDynamicLights() ? RayTracing.PACK_DYNAMIC : 0);
    }

    // Addresses are two ints, low word first, 0 while there is nothing to trace
    public static void addUniforms(UniformHolder uniforms) {
        final RayTracingEngine rt = SDLGPUGate.rayTracing();
        uniforms
            .uniform2i(PER_FRAME, "angelica_rtTlas", () -> address(tlas, rt.packTlas()))
            .uniform2i(PER_FRAME, "angelica_rtRecords", () -> address(records, rt.packRecords()))
            .uniform3f(PER_FRAME, "angelica_rtCamera", () -> {
                final Vector3d position = RenderingState.INSTANCE.getCameraPosition();
                return camera.set((float) (position.x - rt.packOriginX()), (float) position.y, (float) (position.z - rt.packOriginZ()));
            })
            // light grid, see VkRtLights
            .uniform2i(PER_FRAME, "angelica_rtLights", () -> address(lights, rt.packLights()))
            .uniform2i(PER_FRAME, "angelica_rtLightCells", () -> address(lightCells, rt.packLightCells()))
            .uniform2i(PER_FRAME, "angelica_rtLightIds", () -> address(lightIds, rt.packLightIds()))
            // area lights, see VkRtAreaLights
            .uniform2i(PER_FRAME, "angelica_rtAreaLights", () -> address(areaLights, rt.packAreaLights()))
            .uniform2i(PER_FRAME, "angelica_rtAreaCells", () -> address(areaCells, rt.packAreaCells()))
            .uniform2i(PER_FRAME, "angelica_rtAreaIndices", () -> address(areaIndices, rt.packAreaIndices()))
            .uniform1i(PER_FRAME, "angelica_rtAreaCount", rt::packAreaCount)
            .uniform2i(PER_FRAME, "angelica_rtAreaAggregates", () -> address(areaAggregates, rt.packAreaAggregates()))
            .uniform1i(PER_FRAME, "angelica_rtAreaAggregateCount", rt::packAreaAggregateCount)
            .uniform4f(PER_FRAME, "angelica_rtAreaGrid", () -> areaGrid.set(rt.packAreaGridX(), 0f, rt.packAreaGridZ(), RayTracing.AREA_CELL))
            .uniform3i(PER_FRAME, "angelica_rtAreaGridSize", () -> areaGridSize.set(RayTracing.AREA_GRID_XZ, RayTracing.AREA_GRID_Y, RayTracing.AREA_GRID_XZ))
            .uniform4f(PER_FRAME, "angelica_rtLightGrid", () -> lightGrid.set(rt.packLightGridX(), 0f, rt.packLightGridZ(), RayTracing.LIGHT_CELL))
            .uniform3i(PER_FRAME, "angelica_rtLightGridSize", () -> lightGridSize.set(RayTracing.LIGHT_GRID_XZ, RayTracing.LIGHT_GRID_Y, RayTracing.LIGHT_GRID_XZ))
            .uniform1i(PER_FRAME, "angelica_rtLightCount", rt::packLightCount)
            // light that comes back from walls, see VkRtBounce
            .uniform2i(PER_FRAME, "angelica_rtBounce", () -> address(bounce, rt.packBounceLight()))
            // light of the area lights stored on the surfaces, see VkRtSpots
            .uniform2i(PER_FRAME, "angelica_rtStored", () -> address(stored, rt.packStoredLight()))
            .uniform2i(PER_FRAME, "angelica_rtDynLights", () -> address(dynamicLights, rt.packDynamicLights()))
            .uniform1i(PER_FRAME, "angelica_rtDynLightCount", rt::packDynamicLightCount)
            // dimension id, 1.7.10 has no good uniform for it
            .uniform1i(PER_FRAME, "angelica_dimension", () -> {
                final WorldClient world = Minecraft.getMinecraft().theWorld;
                return world == null ? 0 : world.provider.dimensionId;
            });
    }

    public static boolean listsLightIds() {
        final ShaderPack pack = Iris.getCurrentPack().orElse(null);
        return pack != null && pack.tracingLightIds() != null;
    }

    // Block ids of the pack and its listed lights. Any thread
    static LightIds lightIds() {
        final ShaderPack pack = Iris.getCurrentPack().orElse(null);
        final Reference2ObjectMap<Block, Int2IntMap> matches = BlockRenderingSettings.INSTANCE.getBlockMetaMatches();
        LightIds known = packLightIds;
        if (known == null || known.pack != pack || known.ids != matches) {
            known = new LightIds(pack, matches);
            packLightIds = known;
        }
        return known;
    }

    static final class LightIds {
        private final ShaderPack pack;
        private final Reference2ObjectMap<Block, Int2IntMap> ids;
        private final Reference2ObjectOpenHashMap<Block, Int2IntMap> named = new Reference2ObjectOpenHashMap<>();
        private final byte[] levels = new byte[0x10000];

        private LightIds(ShaderPack pack, Reference2ObjectMap<Block, Int2IntMap> ids) {
            this.pack = pack;
            this.ids = ids;
            final String text = pack == null ? null : pack.tracingLightIds();
            if (text == null || ids == null || !parse(text)) return;
            int metas = 0;
            for (final Reference2ObjectMap.Entry<Block, Int2IntMap> entry : ids.reference2ObjectEntrySet()) {
                for (final int id : entry.getValue().values()) {
                    if (id >= 0 && id <= 0xFFFF && levels[id] != 0) {
                        named.put(entry.getKey(), entry.getValue());
                        break;
                    }
                }
                if (!named.containsKey(entry.getKey())) continue;
                for (int meta = 0; meta < 16; meta++) {
                    final int id = BlockMaterialMapping.resolveId(entry.getValue(), meta);
                    if (id >= 0 && id <= 0xFFFF && levels[id] != 0) metas++;
                }
            }
            Iris.logger.info("angelica.rt.lights.ids: {} blocks, {} of their metas 0-15, join the light grid", named.size(), metas);
        }

        // id or from-to, with an optional :level
        private boolean parse(String text) {
            boolean any = false;
            for (final String token : text.trim().split("[\\s,]+")) {
                if (token.isEmpty()) continue;
                try {
                    final int colon = token.indexOf(':');
                    final String range = colon < 0 ? token : token.substring(0, colon);
                    final int level = colon < 0 ? 15 : Integer.parseInt(token.substring(colon + 1));
                    final int dash = range.indexOf('-', 1);
                    final int from = Integer.parseInt(dash < 0 ? range : range.substring(0, dash));
                    final int to = dash < 0 ? from : Integer.parseInt(range.substring(dash + 1));
                    if (level < 1 || level > 15 || from < 0 || to > 0xFFFF || from > to) throw new NumberFormatException();
                    for (int id = from; id <= to; id++) levels[id] = (byte) level;
                    any = true;
                } catch (NumberFormatException e) {
                    Iris.logger.warn("angelica.rt.lights.ids: \"{}\" left out, expected id, id-id or either with :level (1 to 15)", token);
                }
            }
            return any;
        }

        int level(int id) {
            return id >= 0 && id <= 0xFFFF ? levels[id] : 0;
        }

        int extraLevel(Block block, IBlockAccess region, int x, int y, int z) {
            final Int2IntMap metas = named.get(block);
            if (metas == null) return 0;
            final int id = BlockMaterialMapping.resolveId(metas, region.getBlockMetadata(x, y, z));
            return id >= 0 && id <= 0xFFFF ? levels[id] : 0;
        }

        // 0xFFFF without one
        int id(Block block, IBlockAccess region, int x, int y, int z) {
            final Int2IntMap metas = ids == null ? null : ids.get(block);
            if (metas == null) return 0xFFFF;
            final int id = BlockMaterialMapping.resolveId(metas, region.getBlockMetadata(x, y, z));
            return id >= 0 && id < 0xFFFF ? id : 0xFFFF;
        }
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

    // The mode changed but the sections stayed, mesh them again
    public static void reloadTerrainIfAsked() {
        final Minecraft mc = Minecraft.getMinecraft();
        if (SDLGPUGate.rayTracing().takeTerrainReload() && mc.theWorld != null && mc.renderGlobal != null) mc.renderGlobal.loadRenderers();
    }
}
