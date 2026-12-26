package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing.BlockLight;
import com.gtnewhorizons.angelica.glsm.rt.RayTracingEngine;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

import java.util.List;

public final class VkRtEngine implements RayTracingEngine {
    public static final VkRtEngine INSTANCE = new VkRtEngine();

    private VkRtEngine() {}

    @Override
    public boolean active() {
        return VkRt.active();
    }

    @Override
    public String gpuName() {
        return VkRt.gpuName();
    }

    @Override
    public void debugLines(List<String> out) {
        VkRt.debugLines(out);
    }

    @Override
    public String stats(int part) {
        return VkRt.stats(part);
    }

    @Override
    public String report() {
        return VkRt.report();
    }

    @Override
    public String buildTimes() {
        return VkRt.buildTimes();
    }

    @Override
    public long packTlas() {
        return VkRt.packTlas();
    }

    @Override
    public long packRecords() {
        return VkRt.packRecords();
    }

    @Override
    public int packOriginX() {
        return VkRt.packOriginX();
    }

    @Override
    public int packOriginZ() {
        return VkRt.packOriginZ();
    }

    @Override
    public long packLights() {
        return VkRt.packLights();
    }

    @Override
    public long packLightCells() {
        return VkRt.packLightCells();
    }

    @Override
    public long packLightIds() {
        return VkRt.packLightIds();
    }

    @Override
    public int packLightGridX() {
        return VkRt.packLightGridX();
    }

    @Override
    public int packLightGridZ() {
        return VkRt.packLightGridZ();
    }

    @Override
    public int packLightCount() {
        return VkRt.packLightCount();
    }

    @Override
    public long packAreaLights() {
        return VkRt.packAreaLights();
    }

    @Override
    public long packAreaCells() {
        return VkRt.packAreaCells();
    }

    @Override
    public long packAreaIndices() {
        return VkRt.packAreaIndices();
    }

    @Override
    public long packAreaAggregates() {
        return VkRt.packAreaAggregates();
    }

    @Override
    public int packAreaAggregateCount() {
        return VkRt.packAreaAggregateCount();
    }

    @Override
    public int packAreaCount() {
        return VkRt.packAreaCount();
    }

    @Override
    public int packAreaGridX() {
        return VkRt.packAreaGridX();
    }

    @Override
    public int packAreaGridZ() {
        return VkRt.packAreaGridZ();
    }

    @Override
    public long packBounceLight() {
        return VkRt.packBounceLight();
    }

    @Override
    public long packStoredLight() {
        return VkRt.packStoredLight();
    }

    @Override
    public long packDynamicLights() {
        return VkRt.packDynamicLights();
    }

    @Override
    public int packDynamicLightCount() {
        return VkRt.packDynamicLightCount();
    }

    @Override
    public boolean takeTerrainReload() {
        return VkRt.takeTerrainReload();
    }

    @Override
    public boolean surveyLights(int mode) {
        return VkRt.surveyLights(mode);
    }

    @Override
    public Object prepareSection(ChunkBuildOutput output, BlockLight light) {
        return VkRt.prepareSection(output, light);
    }

    @Override
    public void sectionBuilt(ChunkBuildOutput output, BlockLight light) {
        VkRt.sectionBuilt(output, light);
    }

    @Override
    public void worldGone() {
        VkRt.worldGone();
    }

    @Override
    public void frame(int frame, BlockLight light, double cameraX, double cameraY, double cameraZ) {
        VkRt.frame(frame, light, cameraX, cameraY, cameraZ);
    }

    @Override
    public void afterWorld() {
        VkRt.afterWorld();
    }

    @Override
    public boolean capturingEntities() {
        return VkRtEntities.capturing();
    }

    @Override
    public int entityPart(float x, float y, float z, boolean block) {
        return VkRtEntities.part(x, y, z, block);
    }

    @Override
    public void entityQuad(int part, float[] corners, int[] look) {
        VkRtEntities.quad(part, corners, look);
    }
}
