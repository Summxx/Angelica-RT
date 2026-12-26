package com.gtnewhorizons.angelica.glsm.rt;

import com.gtnewhorizons.angelica.glsm.rt.RayTracing.BlockLight;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;

import java.util.List;

/** The engine as the game sees it, see SDLGPUGate.rayTracing(). NONE when there is no SDL GPU. */
public interface RayTracingEngine {
    boolean active();

    String gpuName();

    void debugLines(List<String> out);

    // Short numbers for the dev page. part: PACK_TRACES for the terrain, or one of the extras. Null when it has none
    String stats(int part);

    // GPU, driver, self-test
    String report();

    // What the builds cost per frame. Null while nothing is built
    String buildTimes();

    long packTlas();

    long packRecords();

    int packOriginX();

    int packOriginZ();

    long packLights();

    long packLightCells();

    long packLightIds();

    int packLightGridX();

    int packLightGridZ();

    int packLightCount();

    long packAreaLights();

    long packAreaCells();

    long packAreaIndices();

    long packAreaAggregates();

    int packAreaAggregateCount();

    int packAreaCount();

    int packAreaGridX();

    int packAreaGridZ();

    long packBounceLight();

    long packStoredLight();

    long packDynamicLights();

    int packDynamicLightCount();

    boolean takeTerrainReload();

    boolean surveyLights(int mode);

    // Chunk builder thread: what sectionBuilt can use later, null when it has to do everything
    Object prepareSection(ChunkBuildOutput output, BlockLight light);

    void sectionBuilt(ChunkBuildOutput output, BlockLight light);

    void worldGone();

    void frame(int frame, BlockLight light, double cameraX, double cameraY, double cameraZ);

    void afterWorld();

    boolean capturingEntities();

    // block: part of a block, like a chest
    int entityPart(float x, float y, float z, boolean block);

    // look: see RtEntityAtlas.look
    void entityQuad(int part, float[] corners, int[] look);

    RayTracingEngine NONE = new RayTracingEngine() {
        @Override
        public boolean active() {
            return false;
        }

        @Override
        public String gpuName() {
            return null;
        }

        @Override
        public void debugLines(List<String> out) {}

        @Override
        public String stats(int part) {
            return null;
        }

        @Override
        public String report() {
            return null;
        }

        @Override
        public String buildTimes() {
            return null;
        }

        @Override
        public long packTlas() {
            return 0;
        }

        @Override
        public long packRecords() {
            return 0;
        }

        @Override
        public int packOriginX() {
            return 0;
        }

        @Override
        public int packOriginZ() {
            return 0;
        }

        @Override
        public long packLights() {
            return 0;
        }

        @Override
        public long packLightCells() {
            return 0;
        }

        @Override
        public long packLightIds() {
            return 0;
        }

        @Override
        public int packLightGridX() {
            return 0;
        }

        @Override
        public int packLightGridZ() {
            return 0;
        }

        @Override
        public int packLightCount() {
            return 0;
        }

        @Override
        public long packAreaLights() {
            return 0;
        }

        @Override
        public long packAreaCells() {
            return 0;
        }

        @Override
        public long packAreaIndices() {
            return 0;
        }

        @Override
        public long packAreaAggregates() {
            return 0;
        }

        @Override
        public int packAreaAggregateCount() {
            return 0;
        }

        @Override
        public int packAreaCount() {
            return 0;
        }

        @Override
        public int packAreaGridX() {
            return 0;
        }

        @Override
        public int packAreaGridZ() {
            return 0;
        }

        @Override
        public long packBounceLight() {
            return 0;
        }

        @Override
        public long packStoredLight() {
            return 0;
        }

        @Override
        public long packDynamicLights() {
            return 0;
        }

        @Override
        public int packDynamicLightCount() {
            return 0;
        }

        @Override
        public boolean takeTerrainReload() {
            return false;
        }

        @Override
        public boolean surveyLights(int mode) {
            return false;
        }

        @Override
        public Object prepareSection(ChunkBuildOutput output, BlockLight light) {
            return null;
        }

        @Override
        public void sectionBuilt(ChunkBuildOutput output, BlockLight light) {}

        @Override
        public void worldGone() {}

        @Override
        public void frame(int frame, BlockLight light, double cameraX, double cameraY, double cameraZ) {}

        @Override
        public void afterWorld() {}

        @Override
        public boolean capturingEntities() {
            return false;
        }

        @Override
        public int entityPart(float x, float y, float z, boolean block) {
            return -1;
        }

        @Override
        public void entityQuad(int part, float[] corners, int[] look) {}
    };
}
