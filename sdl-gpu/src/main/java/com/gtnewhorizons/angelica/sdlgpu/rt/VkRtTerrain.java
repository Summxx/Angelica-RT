package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.profiling.Tracy;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.embeddedt.embeddium.impl.gl.attribute.GlVertexAttribute;
import org.embeddedt.embeddium.impl.render.chunk.RenderSection;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;
import org.embeddedt.embeddium.impl.render.chunk.data.BuiltSectionMeshParts;
import org.embeddedt.embeddium.impl.render.chunk.terrain.TerrainRenderPass;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkVertexLayout;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.ChunkVertexType;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.impl.QuadRelativeChunkVertex;
import org.embeddedt.embeddium.impl.render.chunk.vertex.format.impl.VanillaLikeChunkVertex;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryTrianglesDataKHR;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo;
import org.lwjgl.vulkan.VkCommandBufferBeginInfo;
import org.lwjgl.vulkan.VkCommandPoolCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkSubmitInfo;

import java.lang.ref.Cleaner;
import java.nio.LongBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.lwjgl.system.MemoryUtil.*;
import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2;

/** Terrain for packs that trace rays: a BLAS per section, a second one for tinted glass, one TLAS. Client thread. */
final class VkRtTerrain {
    // Instance masks
    static final int WORLD = 0x01;
    // Entities are one instance, with stored lamp light two: what stands still and what moves
    static final int ENTITIES = 0x04, STILL = 0x10, MOVING = 0x20;
    static final int ENTITY_BIT = 0x800000;
    // Tinted glass and ice
    static final int TINTED = 0x08;
    static final int TINTED_BIT = 0x400000;

    private static boolean glass() {
        return VkRt.packGlass();
    }

    // The section's key with a bit of y flipped
    private static final long TINTED_KEY = 1L << 40;
    private static final int MAX_BUILDS_PER_JOB = 64;
    private static final long MAX_VERTEX_BYTES_PER_JOB = 8L << 20;
    private static final long INSTANCE_BYTES = 64;
    // Hit record: 4 uv, 4 RGBA8, 4 light, normal + flags, block id. Flags are in docs/ray-tracing.md
    static final int RECORD_BYTES = 48;

    private static final class Blas {
        long handle;
        long alloc;
        long size;
        long address;
        int triangles;
        long recAlloc;
        long recSize;
        long recAddress;
        // Second (cutout) geometry, 0 when there is none
        long secondRecords;
    }

    private static final class Section {
        RenderSection render;
        int x, y, z;
        Blas blas;
        boolean tinted;
        // place in the TLAS and its table
        int slot;
    }

    // 6 float3 per quad, one record per quad, the first `opaque` quads are solid
    private record Pending(RenderSection render, long key, int x, int y, int z, long data, long records, int vertices, int opaque,
                           boolean tinted) {}

    private record Dead(Blas structure, long dieAt) {}

    // partOf: part per triangle, boxes: two vec4 per part, then two per quad. No quads removes the entities
    private record EntityPending(long data, long partOf, long boxes, int quads, int records) {}

    private static final Tracy.ZoneId Z_BURY = Tracy.zoneId("rtBury");
    private static VkRtContext ctx;
    private static VkDevice vk;
    private static VkRtArena arena;
    private static VkRtArena recordArena;
    private static VkRtBuffer upload;
    private static long commandPool;
    private static VkCommandBuffer commands;
    private static long fence;
    private static int scratchAlign;
    private static VkRtBuffer staging;
    private static VkRtBuffer scratch;
    private static VkRtBuffer instances;
    private static VkRtTimings timings;

    private static final Long2ObjectOpenHashMap<Section> sections = new Long2ObjectOpenHashMap<>();
    // The sections in TLAS order. Only slots that changed are written again: most jobs just move entities
    private static final ArrayList<Section> slots = new ArrayList<>();
    private static final IntArrayList changedSlots = new IntArrayList();
    // Slots both buffers hold, 0 after one of them was replaced
    private static int writtenSlots;
    private static VkRtBuffer writtenInstances, writtenTable;
    // Latest mesh of each section, an older one must not replace it
    private static final Long2ObjectLinkedOpenHashMap<Pending> pending = new Long2ObjectLinkedOpenHashMap<>();
    // Replaced, but the published TLAS still uses them
    private static final ArrayList<Blas> unlinked = new ArrayList<>();
    private static final ArrayDeque<Dead> graveyard = new ArrayDeque<>();

    private static boolean jobInFlight;
    private static int jobEpoch;
    // Goes up when the world goes away, so older jobs don't publish
    private static int epoch;
    private static long jobSubmitNanos;
    private static final ArrayList<Blas> jobRetired = new ArrayList<>();
    private static Blas jobTlas;

    private static Blas tlas; // published: safe to trace
    // What moves, or everything. With stored lamp light what stands still is apart
    static final int MOVING_ONES = 0, STILL_ONES = 1;
    private static final EntityPending[] entityNext = new EntityPending[2];
    // records: part per triangle, secondRecords: the parts' boxes
    private static final Blas[] entityBlas = new Blas[2];
    // Boxes of what stands still and has changed, 6 floats each: in the job, and waiting for one
    private static float[] stillChanges, stillChangesNext;

    private static boolean dirty;
    private static boolean failed;
    private static int lastFrame = Integer.MIN_VALUE;
    private static long tick;
    private static boolean originSet;
    private static int originX, originZ;
    private static double cameraX, cameraY, cameraZ;
    private static long blasBytes;
    private static long triangleCount;
    private static double lastBuildMs;
    private static boolean warnedFormat;
    private static boolean warnedMemory;
    private static RayTracing.BlockLight recordLight;
    private static int recordX, recordY, recordZ;
    // Set while decoding the translucent layer: only quads that tint light are kept
    private static boolean collectTinted;
    private static boolean collectArea;
    private static boolean collectBounce;
    // Sections of the running job, x y z each
    private static final IntArrayList jobSections = new IntArrayList();
    // Pack block id | block light << 16
    private static int packBlock = 0xFFFF;

    private VkRtTerrain() {}

    static long tlasAddress() {
        return tlas == null ? 0 : tlas.address;
    }

    // Two addresses per instance: hit records of the first and second geometry
    static long tableAddress() {
        return tlas == null ? 0 : tlas.recAddress;
    }

    // The TLAS is in blocks, minus (originX, 0, originZ)
    static int originX() {
        return originX;
    }

    static int originZ() {
        return originZ;
    }

    static boolean originSet() {
        return originSet;
    }

    static int frameNumber() {
        return lastFrame;
    }

    static double cameraX() {
        return cameraX;
    }

    static double cameraY() {
        return cameraY;
    }

    static double cameraZ() {
        return cameraZ;
    }

    static void sectionBuilt(ChunkBuildOutput output, RayTracing.BlockLight light) {
        if (failed) return;
        final long start = System.nanoTime();
        final Object before = light.takeGeometry(output);
        Decoded section = before instanceof Decoded d && d.mode == VkRt.mode() && d.take() ? d : null;
        if (section == null) {
            synchronized (DECODE) {
                section = decodeSection(output, light);
            }
        }
        accept(section);
        if (timings != null) timings.add(VkRtTimings.TAKE, System.nanoTime() - start);
    }

    /** A section's triangles, records and area lights, on their way from a chunk builder thread. Unused ones free themselves */
    private static final class Decoded {
        final int mode = VkRt.mode();
        final RenderSection render;
        long data, records, tintData, tintRecords;
        int quads, opaque, tinted;
        boolean hasArea, hasBounce;
        VkRtAreaLights.SectionArea area;
        VkRtBounce.Source bounce;
        // shared with the cleaner, which must not hold the section itself
        AtomicBoolean taken;

        Decoded(RenderSection render) {
            this.render = render;
        }

        // From a builder thread
        void leave() {
            final long[] owned = { data, records };
            final AtomicBoolean gone = new AtomicBoolean();
            taken = gone;
            UNUSED.register(this, () -> {
                if (!gone.compareAndSet(false, true)) return;
                for (final long address : owned) if (address != 0) nmemFree(address);
            });
        }

        boolean take() {
            return taken.compareAndSet(false, true);
        }
    }

    private static final Cleaner UNUSED = Cleaner.create();
    // Decoding uses the static fields below and the emission cache: one section at a time
    private static final Object DECODE = new Object();

    // Chunk builder thread, right after meshing. Null: the client thread decodes it
    static Object prepare(ChunkBuildOutput output, RayTracing.BlockLight light) {
        if (failed) return null;
        // tinted glass asks the world, which only the client thread may
        for (final var entry : output.meshes.reference2ReferenceEntrySet()) {
            if (translucentWanted(entry.getKey())) return null;
        }
        final Decoded section;
        try {
            synchronized (DECODE) {
                section = decodeSection(output, light);
            }
        } catch (Throwable t) {
            // textures being loaded again, for example
            return null;
        }
        section.leave();
        return section;
    }

    private static Decoded decodeSection(ChunkBuildOutput output, RayTracing.BlockLight light) {
        final Decoded section = new Decoded(output.render);
        collectArea = section.hasArea = VkRt.packArea();
        collectBounce = section.hasBounce = VkRt.packBounce();
        if (collectArea) VkRtAreaLights.beginSection();
        if (collectBounce) VkRtBounce.beginSection();
        try {
            decodeGeometry(section, output, light);
            if (collectArea) section.area = VkRtAreaLights.endSection(output.render);
            if (collectBounce) section.bounce = VkRtBounce.endSection(output.render);
        } finally {
            collectArea = collectBounce = false;
        }
        return section;
    }

    private static void decodeGeometry(Decoded section, ChunkBuildOutput output, RayTracing.BlockLight light) {
        final RenderSection render = output.render;
        recordLight = light;
        recordX = render.getChunkX() << 4;
        recordY = render.getChunkY() << 4;
        recordZ = render.getChunkZ() << 4;
        // Solid quads first, then cutout ones
        long capacity = 0;
        long translucent = 0;
        for (final var entry : output.meshes.reference2ReferenceEntrySet()) {
            if (wanted(entry.getKey())) capacity += quadCount(entry.getKey(), entry.getValue());
            else if (translucentWanted(entry.getKey())) translucent += quadCount(entry.getKey(), entry.getValue());
        }
        long data = 0;
        long records = 0;
        int quads = 0;
        int opaque = 0;
        if (capacity > 0) {
            data = nmemAlloc(capacity * 72L);
            records = nmemAlloc(capacity * RECORD_BYTES);
            if (data == 0 || records == 0) {
                // out of native memory: drop the section rather than trace a null address
                if (data != 0) nmemFree(data);
                if (records != 0) nmemFree(records);
                data = records = 0;
                capacity = 0;
                if (!warnedMemory) {
                    warnedMemory = true;
                    VkRt.LOG.warn("world: out of native memory for a section, it is left out of the ray tracing geometry");
                }
            }
            for (int round = 0; round < 2 && capacity > 0; round++) {
                for (final var entry : output.meshes.reference2ReferenceEntrySet()) {
                    final TerrainRenderPass pass = entry.getKey();
                    final boolean cutout = !"solid".equals(pass.name());
                    if (!wanted(pass) || cutout != (round == 1)) continue;
                    final int count = quadCount(pass, entry.getValue());
                    if (count == 0) continue;
                    final long src = memAddress(entry.getValue().vertexBuffer().getDirectBuffer());
                    final long dst = data + quads * 72L;
                    final long rec = records + (long) quads * RECORD_BYTES;
                    quads += decode(pass.vertexType(), src, count, dst, rec, cutout);
                }
                if (round == 0) opaque = quads;
            }
            if (quads == 0) {
                nmemFree(data);
                data = 0;
                if (records != 0) nmemFree(records);
                records = 0;
            }
        }
        long tintData = 0, tintRecords = 0;
        int tinted = 0;
        if (translucent > 0 && glass()) {
            tintData = nmemAlloc(translucent * 72L);
            tintRecords = nmemAlloc(translucent * RECORD_BYTES);
            collectTinted = true;
            try {
                if (tintData != 0 && tintRecords != 0) {
                    for (final var entry : output.meshes.reference2ReferenceEntrySet()) {
                        final TerrainRenderPass pass = entry.getKey();
                        if (!translucentWanted(pass)) continue;
                        final int count = quadCount(pass, entry.getValue());
                        if (count == 0) continue;
                        final long src = memAddress(entry.getValue().vertexBuffer().getDirectBuffer());
                        final long dst = tintData + tinted * 72L, rec = tintRecords + (long) tinted * RECORD_BYTES;
                        tinted += decode(pass.vertexType(), src, count, dst, rec, false);
                    }
                }
            } finally {
                collectTinted = false;
                if (tinted == 0 || tintData == 0 || tintRecords == 0) {
                    if (tintData != 0) nmemFree(tintData);
                    if (tintRecords != 0) nmemFree(tintRecords);
                    tintData = tintRecords = 0;
                    tinted = 0;
                }
            }
        }
        section.data = data;
        section.records = records;
        section.quads = quads;
        section.opaque = opaque;
        section.tintData = tintData;
        section.tintRecords = tintRecords;
        section.tinted = tinted;
    }

    // Client thread
    private static void accept(Decoded section) {
        final RenderSection render = section.render;
        if (section.hasArea) VkRtAreaLights.publishSection(render, section.area);
        if (section.hasBounce) VkRtBounce.publishSection(render, section.bounce);
        long tintData = section.tintData, tintRecords = section.tintRecords;
        final int tinted = section.tinted;
        final long key = key(render.getChunkX(), render.getChunkY(), render.getChunkZ());
        queue(new Pending(render, key, render.getChunkX(), render.getChunkY(), render.getChunkZ(), section.data, section.records, section.quads * 6, section.opaque, false));
        if (glass()) {
            final long tintKey = key ^ TINTED_KEY;
            if (tinted > 0) {
                final long trimmed = nmemRealloc(tintData, tinted * 72L), trimmedRecs = nmemRealloc(tintRecords, (long) tinted * RECORD_BYTES);
                if (trimmed != 0) tintData = trimmed;
                if (trimmedRecs != 0) tintRecords = trimmedRecs;
            }
            // Not opaque, rays take its colour. An empty one removes the old one
            if (tinted > 0 || sections.containsKey(tintKey) || pending.containsKey(tintKey)) {
                queue(new Pending(render, tintKey, render.getChunkX(), render.getChunkY(), render.getChunkZ(), tintData, tintRecords, tinted * 6, 0, true));
            }
        }
    }

    private static void queue(Pending p) {
        final Pending older = pending.put(p.key(), p);
        if (older != null) release(older);
    }

    private static void release(Pending p) {
        if (p.data() != 0) nmemFree(p.data());
        if (p.records() != 0) nmemFree(p.records());
    }

    private static boolean wanted(TerrainRenderPass pass) {
        return "solid".equals(pass.name()) || pass.name().startsWith("cutout");
    }

    private static boolean translucentWanted(TerrainRenderPass pass) {
        return glass() && "translucent".equals(pass.name());
    }

    private static int quadCount(TerrainRenderPass pass, BuiltSectionMeshParts mesh) {
        final ChunkVertexType type = pass.vertexType();
        final int length = mesh.vertexBuffer().getLength();
        final int format = formatOf(type);
        if ((format & FORMAT_KIND) == FORMAT_QUADS) return length / ((format & 0xFFFF) + 4 * QuadRelativeChunkVertex.VERTEX_STRIDE);
        if ((format & FORMAT_KIND) == FORMAT_FLOATS) return length / (4 * (format & 0xFFFF));
        if (!warnedFormat) {
            warnedFormat = true;
            VkRt.LOG.warn("world: terrain vertex format {} is not decoded yet, no ray tracing geometry", type.getClass().getName());
        }
        return 0;
    }

    // Vertex type, stride in the low 16 bits. 0 when unknown
    private static final int FORMAT_KIND = 3 << 16, FORMAT_QUADS = 1 << 16, FORMAT_FLOATS = 2 << 16;
    private static ChunkVertexType formatType;
    private static int formatCode;
    // Where the pack's vertex format has the block id and light, -1 without
    private static boolean formatPackHeader;
    private static int formatEntityAt, formatMidBlockAt;

    private static int formatOf(ChunkVertexType type) {
        if (type == formatType) return formatCode;
        final ChunkVertexLayout layout = type.getLayout();
        int code = 0;
        formatPackHeader = false;
        formatEntityAt = formatMidBlockAt = -1;
        packBlock = 0xFFFF;
        if (layout.header() != null) {
            if (layout.vertex() == QuadRelativeChunkVertex.VERTEX_FORMAT && layout.header().verticesPerRecord() == 4) {
                code = FORMAT_QUADS | layout.header().format().getStride();
                formatPackHeader = layout.header().format().getStride() > QuadRelativeChunkVertex.HEADER_STRIDE;
            }
        } else {
            int same = 0;
            for (final GlVertexAttribute a : layout.vertex().getAttributes()) {
                for (final GlVertexAttribute b : VanillaLikeChunkVertex.VERTEX_FORMAT.getAttributes()) {
                    if (a.getPointer() < 28 && a.getName().equals(b.getName()) && a.getPointer() == b.getPointer() && a.getFormat().equals(b.getFormat()) && a.getCount() == b.getCount()) same++;
                }
                if (a.getName().equals("mc_Entity")) formatEntityAt = a.getPointer();
                if (a.getName().equals("at_midBlock")) formatMidBlockAt = a.getPointer();
            }
            if (same == 4) code = FORMAT_FLOATS | layout.vertex().getStride();
        }
        formatType = type;
        return formatCode = code;
    }

    private static int decode(ChunkVertexType type, long src, int quads, long dst, long rec, boolean cutout) {
        final int format = formatOf(type);
        if ((format & FORMAT_KIND) == FORMAT_QUADS) return decodeQuadRelative(src, quads, format & 0xFFFF, dst, rec, cutout);
        return decodeFloats(src, quads, format & 0xFFFF, dst, rec, cutout);
    }

    private static long key(int x, int y, int z) {
        return ((long) (x & 0x3FFFFF) << 42) | ((long) (y & 0xFFFFF) << 22) | (z & 0x3FFFFF);
    }

    private static final int[] CORNERS = { 0, 1, 2, 0, 2, 3 };

    // Writes two triangles and the hit record. 0 when the quad was skipped
    private static int emitQuad(long dst, long rec, float[] quad, float[] uv, int[] rgba, int[] light, int material, boolean cutout) {
        if (collectTinted && (!normal(quad, faceNormal) || (blockInfo(quad) & RayTracing.TINTS_LIGHT) == 0)) return 0;
        for (int i = 0; i < 6; i++) {
            final int c = CORNERS[i] * 3;
            memPutFloat(dst + i * 12L, quad[c]);
            memPutFloat(dst + i * 12L + 4, quad[c + 1]);
            memPutFloat(dst + i * 12L + 8, quad[c + 2]);
        }
        if (collectArea && !collectTinted) VkRtAreaLights.quad(quad, uv, rgba, packBlock, cutout, recordLight);
        if (rec != 0) writeRecord(rec, quad, uv, rgba, light, (material & 7) | (cutout ? 8 : 0));
        return 1;
    }

    private static final float[] faceNormal = new float[3];

    private static void writeRecord(long rec, float[] quad, float[] uv, int[] rgba, int[] light, int flags) {
        final float centerU = (uv[0] + uv[2] + uv[4] + uv[6]) * 0.25f;
        final float centerV = (uv[1] + uv[3] + uv[5] + uv[7]) * 0.25f;
        for (int c = 0; c < 4; c++) {
            memPutInt(rec + c * 4L, unorm16(uv[c * 2], centerU) | (unorm16(uv[c * 2 + 1], centerV) << 16));
            memPutInt(rec + 16 + c * 4L, rgba[c]);
        }
        memPutInt(rec + 32, (light[0] & 0xFFFF) | (light[1] << 16));
        memPutInt(rec + 36, (light[2] & 0xFFFF) | (light[3] << 16));
        final boolean area = normal(quad, faceNormal);
        final int packed = area ? packNormal(faceNormal) : 127 << 8;
        int look = 0;
        if (collectBounce && !collectTinted && recordLight != null) {
            look = look(recordLight.look(centerU, centerV), rgba);
            if (area) VkRtBounce.quad(quad, faceNormal, Math.max(Math.max(light[0], light[1]), Math.max(light[2], light[3])) >>> 12 & 15, look);
        }
        // already in the pack's vertices, no need to ask the world
        memPutInt(rec + 40, packed | ((flags | (packBlock >>> 16 & 15) << 4) << 24));
        memPutInt(rec + 44, packBlock & 0xFFFF | look << 16);
    }

    // Mean colour of a quad, gamma coded, and how much of its texture is there: 4 bits each. texture: 8 bits each
    private static int look(int texture, int[] rgba) {
        int out = texture >>> 28 << 12;
        for (int c = 0; c < 3; c++) {
            final int shift = c * 8;
            final int tint = (rgba[0] >>> shift & 0xFF) + (rgba[1] >>> shift & 0xFF) + (rgba[2] >>> shift & 0xFF) + (rgba[3] >>> shift & 0xFF);
            // never all of the light: it would go round for ever
            out |= Math.min(14, ((texture >>> shift & 0xFF) * tint * 15 + 255 * 510) / (255 * 1020)) << c * 4;
        }
        return out;
    }

    // Rounds towards the middle like Celeritas, so a corner stays in its sprite
    private static int unorm16(float value, float center) {
        final float scaled = value * 65536f;
        final float middle = center * 65536f;
        final double rounded = scaled < middle ? Math.ceil(scaled) : scaled > middle ? Math.floor(scaled) : Math.rint(scaled);
        return (int) Math.max(0, Math.min(65535, rounded));
    }

    // Light and tint of the block behind the middle of the face
    private static int blockInfo(float[] q) {
        if (recordLight == null) return 0;
        final float x = (q[0] + q[3] + q[6] + q[9]) * 0.25f - faceNormal[0] * 0.01f;
        final float y = (q[1] + q[4] + q[7] + q[10]) * 0.25f - faceNormal[1] * 0.01f;
        final float z = (q[2] + q[5] + q[8] + q[11]) * 0.25f - faceNormal[2] * 0.01f;
        try {
            return recordLight.at(recordX + (int) Math.floor(x), recordY + (int) Math.floor(y), recordZ + (int) Math.floor(z));
        } catch (Throwable t) {
            return 0;
        }
    }

    // False when the quad has no area
    private static boolean normal(float[] q, float[] out) {
        return triangleNormal(q, 3, out) || triangleNormal(q, 6, out);
    }

    private static int packNormal(float[] n) {
        return snorm8(n[0]) | (snorm8(n[1]) << 8) | (snorm8(n[2]) << 16);
    }

    private static boolean triangleNormal(float[] q, int b, float[] out) {
        final int c = b + 3;
        final float ax = q[b] - q[0], ay = q[b + 1] - q[1], az = q[b + 2] - q[2];
        final float bx = q[c] - q[0], by = q[c + 1] - q[1], bz = q[c + 2] - q[2];
        final float nx = ay * bz - az * by;
        final float ny = az * bx - ax * bz;
        final float nz = ax * by - ay * bx;
        final float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        if (length == 0f) return false;
        out[0] = nx / length;
        out[1] = ny / length;
        out[2] = nz / length;
        return true;
    }

    private static int snorm8(float value) {
        return Math.round(value * 127f) & 0xFF;
    }

    private static int shade(int rgba, int ao) {
        if (ao == 255) return rgba;
        final int r = (rgba & 0xFF) * ao / 255, g = ((rgba >>> 8) & 0xFF) * ao / 255, b = ((rgba >>> 16) & 0xFF) * ao / 255;
        return (rgba & 0xFF000000) | (b << 16) | (g << 8) | r;
    }

    private static int decodeQuadRelative(long src, int quads, int header, long dst, long rec, boolean cutout) {
        final int stride = QuadRelativeChunkVertex.VERTEX_STRIDE;
        final float[] quad = new float[12];
        final float[] uv = new float[8];
        final int[] rgba = new int[4];
        final int[] light = new int[4];
        int written = 0;
        for (int q = 0; q < quads; q++) {
            final long record = src + (long) q * (header + 4 * stride);
            final int packed = memGetInt(record);
            final int originX = ((packed & 0x7F) - 32) << 18;
            final int originY = (((packed >>> 7) & 0x7F) - 32) << 18;
            final int originZ = (((packed >>> 14) & 0x7F) - 32) << 18;
            final int shift = (packed >>> 21) & 7;
            final int material = memGetInt(record + 4) & 0xF;
            if (formatPackHeader) packBlock = (memGetInt(record + 4) >>> RayTracing.PACK_BLOCK_SHIFT & 0xFFFF) | (memGetInt(record + 4) >>> RayTracing.PACK_LIGHT_SHIFT & 15) << 16;
            for (int c = 0; c < 4; c++) {
                final long v = record + header + (long) c * stride;
                final int low = memGetInt(v + 16);
                final int x = ((memGetShort(v) & 0xFFFF) << 5) | (low & 0x1F);
                final int y = ((memGetShort(v + 2) & 0xFFFF) << 5) | ((low >>> 5) & 0x1F);
                final int z = ((memGetShort(v + 4) & 0xFFFF) << 5) | ((low >>> 10) & 0x1F);
                quad[c * 3] = (originX + (x << shift)) * (1.0f / 1048576.0f);
                quad[c * 3 + 1] = (originY + (y << shift)) * (1.0f / 1048576.0f);
                quad[c * 3 + 2] = (originZ + (z << shift)) * (1.0f / 1048576.0f);
                if (rec != 0) {
                    uv[c * 2] = (((memGetShort(v + 8) & 0xFFFF) << 4) | ((low >>> 15) & 0xF)) * (1.0f / 1048576.0f);
                    uv[c * 2 + 1] = (((memGetShort(v + 10) & 0xFFFF) << 4) | ((low >>> 19) & 0xF)) * (1.0f / 1048576.0f);
                    rgba[c] = shade(memGetInt(v + 12), (low >>> 23) & 0xFF);
                    light[c] = memGetShort(v + 6) & 0xFFFF;
                }
            }
            written += emitQuad(dst + written * 72L, rec == 0 ? 0 : rec + (long) written * RECORD_BYTES, quad, uv, rgba, light, material, cutout);
        }
        return written;
    }

    private static int decodeFloats(long src, int quads, int stride, long dst, long rec, boolean cutout) {
        final float[] quad = new float[12];
        final float[] uv = new float[8];
        final int[] rgba = new int[4];
        final int[] light = new int[4];
        int written = 0;
        for (int q = 0; q < quads; q++) {
            for (int c = 0; c < 4; c++) {
                final long v = src + (q * 4L + c) * stride;
                quad[c * 3] = memGetFloat(v);
                quad[c * 3 + 1] = memGetFloat(v + 4);
                quad[c * 3 + 2] = memGetFloat(v + 8);
                if (rec != 0) {
                    uv[c * 2] = memGetFloat(v + 16);
                    uv[c * 2 + 1] = memGetFloat(v + 20);
                    rgba[c] = memGetInt(v + 12);
                    light[c] = memGetInt(v + 24) >>> 16;
                }
            }
            final int material = memGetInt(src + q * 4L * stride + 24) & 0xFF;
            // mc_Entity: (id + 1) << 1 | render type. at_midBlock: light in the last byte
            if (formatEntityAt >= 0 && formatMidBlockAt >= 0) {
                packBlock = ((memGetInt(src + q * 4L * stride + formatEntityAt) >>> 1) - 1 & 0xFFFF) | (memGetByte(src + q * 4L * stride + formatMidBlockAt + 3) & 15) << 16;
            }
            written += emitQuad(dst + written * 72L, rec == 0 ? 0 : rec + (long) written * RECORD_BYTES, quad, uv, rgba, light, material, cutout);
        }
        return written;
    }

    static void frame(int frame, double cameraX, double cameraY, double cameraZ) {
        if (failed || frame == lastFrame) return;
        lastFrame = frame;
        VkRtTerrain.cameraX = cameraX;
        VkRtTerrain.cameraY = cameraY;
        VkRtTerrain.cameraZ = cameraZ;
        try {
            if (ctx == null) init();
            tick++;
            timings.frame();
            if (!originSet) {
                originX = (int) Math.floor(cameraX) & ~15;
                originZ = (int) Math.floor(cameraZ) & ~15;
                originSet = true;
            }
            pumpJobs((tick & 31) == 0);
        } catch (Throwable t) {
            stop(t);
        }
    }

    // Second call after the world is drawn, for its entities
    static void pump() {
        if (failed || ctx == null) return;
        try {
            pumpJobs(false);
        } catch (Throwable t) {
            stop(t);
        }
    }

    private static void pumpJobs(boolean sweep) {
        Tracy.beginZone(Z_BURY);
        if (jobInFlight && vkGetFenceStatus(vk, fence) == VK_SUCCESS) publish();
        bury();
        if (sweep) dropDisposed();
        Tracy.endZone();
        if (!jobInFlight && (dirty || !pending.isEmpty() || entityNext[0] != null || entityNext[1] != null)) {
            final long start = System.nanoTime();
            startJob();
            timings.add(VkRtTimings.JOB, System.nanoTime() - start);
        }
    }

    private static void stop(Throwable t) {
        // Probably out of video memory: stop tracing, frames in flight keep what they use
        failed = true;
        if (tlas != null) graveyard.add(new Dead(tlas, tick + VkRtRetired.KEEP_FRAMES));
        tlas = null;
        for (final Pending p : pending.values()) release(p);
        pending.clear();
        dropEntityNext(0);
        dropEntityNext(1);
        VkRt.LOG.error("world: ray tracing geometry stopped after an error", t);
    }

    // The next build brings them back
    static void dropEntities() {
        for (int kind = 0; kind < 2; kind++) {
            dropEntityNext(kind);
            if (entityBlas[kind] == null) continue;
            unlinked.add(entityBlas[kind]);
            entityBlas[kind] = null;
            dirty = true;
        }
        stillChangesNext = null;
        VkRtEntities.reset();
    }

    // changes: see stillChanges, null without
    static void entities(int kind, long data, long partOf, long boxes, int quads, int records, float[] changes) {
        dropEntityNext(kind);
        if (changes != null) stillChangesNext = joined(stillChangesNext, changes);
        entityNext[kind] = new EntityPending(data, partOf, boxes, quads, records);
        if (failed || ctx == null) dropEntityNext(kind);
    }

    private static float[] joined(float[] a, float[] b) {
        if (a == null) return b;
        final float[] all = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, all, a.length, b.length);
        return all;
    }

    private static void dropEntityNext(int kind) {
        if (entityNext[kind] != null) release(entityNext[kind]);
        entityNext[kind] = null;
    }

    private static void release(EntityPending e) {
        if (e.data() != 0) nmemFree(e.data());
        if (e.partOf() != 0) nmemFree(e.partOf());
        if (e.boxes() != 0) nmemFree(e.boxes());
    }

    private static void init() {
        ctx = VkRt.context();
        vk = ctx.device;
        arena = new VkRtArena(ctx, VkRtBuffer.STORAGE);
        recordArena = new VkRtArena(ctx, VkRtBuffer.RECORDS);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final LongBuffer pHandle = stack.mallocLong(1);
            VkRtBuffer.check(vkCreateCommandPool(vk, VkCommandPoolCreateInfo.calloc(stack).sType$Default()
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(ctx.queueFamily), null, pHandle), "vkCreateCommandPool");
            commandPool = pHandle.get(0);
            final PointerBuffer pCommands = stack.mallocPointer(1);
            VkRtBuffer.check(vkAllocateCommandBuffers(vk, VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                .commandPool(commandPool).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), pCommands), "vkAllocateCommandBuffers");
            commands = new VkCommandBuffer(pCommands.get(0), vk);
            VkRtBuffer.check(vkCreateFence(vk, VkFenceCreateInfo.calloc(stack).sType$Default(), null, pHandle), "vkCreateFence");
            fence = pHandle.get(0);

            final VkPhysicalDeviceAccelerationStructurePropertiesKHR limits = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
            vkGetPhysicalDeviceProperties2(ctx.physicalDevice, VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(limits.address()));
            scratchAlign = Math.max(1, limits.minAccelerationStructureScratchOffsetAlignment());
            timings = new VkRtTimings(ctx);
        }
    }

    // Celeritas doesn't dispose sections one by one here, so everything goes to the graveyard
    static void worldGone() {
        for (final Pending p : pending.values()) release(p);
        pending.clear();
        if (ctx == null) return;
        epoch++;
        final long dieAt = tick + VkRtRetired.KEEP_FRAMES;
        if (tlas != null) graveyard.add(new Dead(tlas, dieAt));
        tlas = null;
        for (final Section section : sections.values()) graveyard.add(new Dead(section.blas, dieAt));
        sections.clear();
        forgetSlots();
        for (final Blas blas : unlinked) graveyard.add(new Dead(blas, dieAt));
        unlinked.clear();
        for (final Blas blas : jobRetired) graveyard.add(new Dead(blas, dieAt));
        jobRetired.clear();
        for (int kind = 0; kind < 2; kind++) {
            if (entityBlas[kind] != null) graveyard.add(new Dead(entityBlas[kind], dieAt));
            entityBlas[kind] = null;
            dropEntityNext(kind);
        }
        stillChanges = stillChangesNext = null;
        VkRtEntities.reset();
        blasBytes = triangleCount = 0;
        dirty = false;
        originSet = false;
    }

    private static void publish() {
        jobInFlight = false;
        lastBuildMs = (System.nanoTime() - jobSubmitNanos) / 1e6;
        timings.read();
        final int[] built = jobSections.toIntArray();
        jobSections.clear();
        final long dieAt = tick + VkRtRetired.KEEP_FRAMES;
        if (jobEpoch != epoch) {
            // from a world that is gone
            if (jobTlas != null) graveyard.add(new Dead(jobTlas, dieAt));
            jobTlas = null;
            return;
        }
        if (tlas != null) graveyard.add(new Dead(tlas, dieAt));
        tlas = jobTlas;
        VkRtTrace.log("PUBLISH " + (tlas == null ? "nothing" : "tlas=" + VkRtTrace.hex(tlas.address) + " table=" + VkRtTrace.hex(tlas.recAddress) + " tableBytes=" + tlas.recSize));
        jobTlas = null;
        for (final Blas blas : jobRetired) graveyard.add(new Dead(blas, dieAt));
        jobRetired.clear();
        if (VkRt.packBounce()) for (int i = 0; i < built.length; i += 3) VkRtBounce.traced(built[i], built[i + 1], built[i + 2]);
        if (stillChanges != null && VkRt.packStored()) {
            for (int i = 0; i < stillChanges.length; i += 6) {
                VkRtSpots.changed(stillChanges[i], stillChanges[i + 1], stillChanges[i + 2], stillChanges[i + 3], stillChanges[i + 4], stillChanges[i + 5], 0f);
            }
        }
        stillChanges = null;
    }

    private static void bury() {
        // a running job may still read what was retired after its submit
        if (jobInFlight) return;
        while (!graveyard.isEmpty() && graveyard.peek().dieAt() <= tick) {
            final Blas dead = graveyard.poll().structure();
            vkDestroyAccelerationStructureKHR(vk, dead.handle, null);
            arena.free(dead.alloc, dead.size);
            if (dead.recSize != 0) recordArena.free(dead.recAlloc, dead.recSize);
        }
    }

    private static void dropDisposed() {
        for (final ObjectIterator<Section> it = sections.values().iterator(); it.hasNext(); ) {
            final Section section = it.next();
            if (!section.render.isDisposed()) continue;
            it.remove();
            freeSlot(section);
            unlink(section.blas);
        }
    }

    // The last one moves into the gap
    private static void freeSlot(Section section) {
        final Section last = slots.removeLast();
        if (last != section) {
            slots.set(section.slot, last);
            last.slot = section.slot;
            changedSlots.add(last.slot);
        }
        writtenSlots = Math.min(writtenSlots, slots.size());
    }

    private static void forgetSlots() {
        slots.clear();
        changedSlots.clear();
        writtenSlots = 0;
        writtenInstances = writtenTable = null;
    }

    private static void writeSlot(Section section) {
        final long at = instances.mapped + section.slot * INSTANCE_BYTES, row = upload.mapped + section.slot * 16L;
        memPutLong(row, section.blas.recAddress);
        VkRtTrace.log("SLOT " + section.slot + " section=" + section.x + "," + section.y + "," + section.z + " blas=" + VkRtTrace.hex(section.blas.address)
            + " records=" + VkRtTrace.hex(section.blas.recAddress) + " second=" + VkRtTrace.hex(section.blas.secondRecords) + " recordBytes=" + section.blas.recSize);
        memPutLong(row + 8, section.blas.secondRecords);
        memPutFloat(at, 1f);
        memPutLong(at + 4, 0);
        memPutFloat(at + 12, (section.x << 4) - originX);
        memPutFloat(at + 16, 0f);
        memPutFloat(at + 20, 1f);
        memPutFloat(at + 24, 0f);
        memPutFloat(at + 28, section.y << 4);
        memPutLong(at + 32, 0);
        memPutFloat(at + 40, 1f);
        memPutFloat(at + 44, (section.z << 4) - originZ);
        memPutInt(at + 48, section.tinted ? (section.slot & (TINTED_BIT - 1)) | TINTED_BIT | TINTED << 24 : (section.slot & 0xFFFFFF) | WORLD << 24);
        memPutInt(at + 52, VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24);
        memPutLong(at + 56, section.blas.address);
    }

    private static void unlink(Blas blas) {
        unlinked.add(blas);
        blasBytes -= blas.size;
        triangleCount -= blas.triangles;
        dirty = true;
    }

    // Starts at what a full job needs: growing in a frame costs milliseconds
    private static VkRtBuffer grown(VkRtBuffer buffer, long needed, long start, int usage, boolean hostVisible) {
        if (buffer != null && buffer.size >= needed) return buffer;
        final long size = Math.max(needed, buffer == null ? start : buffer.size * 2);
        final VkRtBuffer larger = VkRtBuffer.create(ctx, size, usage, hostVisible);
        if (buffer != null) buffer.destroy(vk);
        return larger;
    }

    private static long alignUp(long value, long alignment) {
        return (value + alignment - 1) / alignment * alignment;
    }

    // Queued sections and a new TLAS in one submit
    private static void startJob() {
        final ArrayList<Pending> builds = new ArrayList<>();
        long vertexBytes = 0;
        while (!pending.isEmpty() && builds.size() < MAX_BUILDS_PER_JOB && vertexBytes < MAX_VERTEX_BYTES_PER_JOB) {
            final Pending p = pending.removeFirst();
            jobSections.add(p.x());
            jobSections.add(p.y());
            jobSections.add(p.z());
            if (p.data() == 0) {
                final Section old = sections.get(p.key());
                if (old != null && old.render == p.render()) {
                    sections.remove(p.key());
                    freeSlot(old);
                    unlink(old.blas);
                }
            } else if (p.render().isDisposed()) {
                release(p);
            } else {
                builds.add(p);
                vertexBytes += p.vertices() * 12L;
            }
        }
        final ArrayList<EntityPending> entities = new ArrayList<>();
        final int[] kinds = new int[2];
        int entityQuads = 0;
        for (int kind = 0; kind < 2; kind++) {
            final EntityPending entity = entityNext[kind];
            entityNext[kind] = null;
            if (entity == null) continue;
            if (entity.quads() > 0) {
                kinds[entities.size()] = kind;
                entities.add(entity);
                entityQuads += entity.quads();
            } else if (entityBlas[kind] != null) {
                jobRetired.add(entityBlas[kind]);
                entityBlas[kind] = null;
                dirty = true;
            }
        }
        if (builds.isEmpty() && !dirty && entities.isEmpty()) return;
        stillChanges = stillChangesNext;
        stillChangesNext = null;

        final int n = builds.size();
        // entities go last
        final int m = n + entities.size();
        VkAccelerationStructureGeometryKHR.Buffer geometries = null;
        VkAccelerationStructureBuildGeometryInfoKHR.Buffer infos = null;
        VkAccelerationStructureBuildRangeInfoKHR.Buffer ranges = null;
        PointerBuffer pRanges = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            final VkAccelerationStructureBuildSizesInfoKHR sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            final LongBuffer pHandle = stack.mallocLong(1);
            final long[] scratchOffsets = new long[m + 1];
            long scratchBytes = scratchAlign;
            // {source offset, arena handle, bytes}
            final ArrayList<long[]> copies = new ArrayList<>();
            // the table comes first and stays where it is
            long uploadOffset = (sections.size() + n + 2) * 16L;
            long uploadBytes = uploadOffset;
            for (final Pending p : builds) uploadBytes += p.vertices() / 6L * RECORD_BYTES;
            for (final EntityPending entity : entities) uploadBytes += alignUp(entity.quads() * 8L, 16) + entity.records() * 32L;
            upload = grown(upload, uploadBytes, 2 * MAX_VERTEX_BYTES_PER_JOB, VkRtBuffer.UPLOAD, true);

            if (m > 0) {
                staging = grown(staging, vertexBytes + entityQuads * 72L, 2 * MAX_VERTEX_BYTES_PER_JOB, VkRtBuffer.BUILD_INPUT, true);
                // opaque geometry, then cutout
                geometries = VkAccelerationStructureGeometryKHR.calloc(2 * m);
                infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(m);
                ranges = VkAccelerationStructureBuildRangeInfoKHR.calloc(2 * m);
                pRanges = memAllocPointer(m);
                long offset = 0;
                for (int i = 0; i < n; i++) {
                    final Pending p = builds.get(i);
                    final long bytes = p.vertices() * 12L;
                    memCopy(p.data(), staging.mapped + offset, bytes);
                    final long recordBytes = p.records() == 0 ? 0 : p.vertices() / 6L * RECORD_BYTES;
                    if (recordBytes > 0) memCopy(p.records(), upload.mapped + uploadOffset, recordBytes);

                    final int quads = p.vertices() / 6;
                    final int[] split = { p.opaque(), quads - p.opaque() };
                    int parts = 0;
                    final int[] triangleCounts = new int[2];
                    long first = 0;
                    for (int part = 0; part < 2; part++) {
                        if (split[part] == 0) continue;
                        final VkAccelerationStructureGeometryKHR geometry = geometries.get(2 * i + parts);
                        // glass counts once per face, cutout too when the pack asked for glass
                        geometry.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                            .flags(part == 0 ? VK_GEOMETRY_OPAQUE_BIT_KHR : p.tinted() || VkRt.cutoutOnce() ? VK_GEOMETRY_NO_DUPLICATE_ANY_HIT_INVOCATION_BIT_KHR : 0);
                        final VkAccelerationStructureGeometryTrianglesDataKHR triangles = geometry.geometry().triangles();
                        triangles.sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(12).maxVertex(split[part] * 6 - 1).indexType(VK_INDEX_TYPE_NONE_KHR);
                        triangles.vertexData().deviceAddress(staging.address + offset + first * 72L);
                        ranges.get(2 * i + parts).primitiveCount(split[part] * 2);
                        triangleCounts[parts++] = split[part] * 2;
                        first += split[part];
                    }
                    offset += bytes;

                    final VkAccelerationStructureBuildGeometryInfoKHR info = infos.get(i);
                    info.sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(VkAccelerationStructureGeometryKHR.create(geometries.get(2 * i).address(), parts)).geometryCount(parts);
                    vkGetAccelerationStructureBuildSizesKHR(vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info,
                        parts == 1 ? stack.ints(triangleCounts[0]) : stack.ints(triangleCounts[0], triangleCounts[1]), sizes);

                    final Blas blas = create(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.accelerationStructureSize(), stack, pHandle);
                    blas.triangles = p.vertices() / 3;
                    if (recordBytes > 0) {
                        blas.recSize = recordBytes;
                        blas.recAlloc = recordArena.alloc(recordBytes);
                        blas.recAddress = recordArena.address(blas.recAlloc);
                        if (parts == 2) blas.secondRecords = blas.recAddress + (long) split[0] * RECORD_BYTES;
                        copies.add(new long[] { uploadOffset, blas.recAlloc, recordBytes });
                        uploadOffset += recordBytes;
                    }
                    info.dstAccelerationStructure(blas.handle);
                    scratchOffsets[i] = scratchBytes;
                    scratchBytes = alignUp(scratchBytes + sizes.buildScratchSize(), scratchAlign);
                    pRanges.put(i, ranges.get(2 * i).address());

                    Section section = sections.get(p.key());
                    if (section == null) {
                        section = new Section();
                        sections.put(p.key(), section);
                        section.slot = slots.size();
                        slots.add(section);
                    } else {
                        jobRetired.add(section.blas);
                        blasBytes -= section.blas.size;
                        triangleCount -= section.blas.triangles;
                    }
                    section.render = p.render();
                    section.tinted = p.tinted();
                    section.x = p.x();
                    section.y = p.y();
                    section.z = p.z();
                    section.blas = blas;
                    changedSlots.add(section.slot);
                    blasBytes += blas.size;
                    triangleCount += blas.triangles;
                }
                for (int e = 0; e < entities.size(); e++) {
                    final EntityPending entity = entities.get(e);
                    final int slot = n + e;
                    final long bytes = entity.quads() * 72L;
                    memCopy(entity.data(), staging.mapped + offset, bytes);
                    // not opaque: a ray leaving a part ignores that part
                    final VkAccelerationStructureGeometryKHR geometry = geometries.get(2 * slot);
                    geometry.sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR).flags(0);
                    final VkAccelerationStructureGeometryTrianglesDataKHR triangles = geometry.geometry().triangles();
                    triangles.sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(12).maxVertex(entity.quads() * 6 - 1).indexType(VK_INDEX_TYPE_NONE_KHR);
                    triangles.vertexData().deviceAddress(staging.address + offset);
                    offset += bytes;
                    ranges.get(2 * slot).primitiveCount(entity.quads() * 2);
                    final VkAccelerationStructureBuildGeometryInfoKHR info = infos.get(slot);
                    info.sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(VkAccelerationStructureGeometryKHR.create(geometry.address(), 1)).geometryCount(1);
                    vkGetAccelerationStructureBuildSizesKHR(vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, stack.ints(entity.quads() * 2), sizes);
                    final Blas blas = create(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, sizes.accelerationStructureSize(), stack, pHandle);
                    blas.triangles = entity.quads() * 2;
                    final long partBytes = alignUp(entity.quads() * 8L, 16);
                    blas.recSize = partBytes + entity.records() * 32L;
                    blas.recAlloc = recordArena.alloc(blas.recSize);
                    blas.recAddress = recordArena.address(blas.recAlloc);
                    blas.secondRecords = blas.recAddress + partBytes;
                    memCopy(entity.partOf(), upload.mapped + uploadOffset, entity.quads() * 8L);
                    memCopy(entity.boxes(), upload.mapped + uploadOffset + partBytes, entity.records() * 32L);
                    copies.add(new long[] { uploadOffset, blas.recAlloc, blas.recSize });
                    uploadOffset += blas.recSize;
                    info.dstAccelerationStructure(blas.handle);
                    scratchOffsets[slot] = scratchBytes;
                    scratchBytes = alignUp(scratchBytes + sizes.buildScratchSize(), scratchAlign);
                    pRanges.put(slot, ranges.get(2 * slot).address());
                    if (entityBlas[kinds[e]] != null) jobRetired.add(entityBlas[kinds[e]]);
                    entityBlas[kinds[e]] = blas;
                }
            }

            // always rebuilt, nothing reaches the new sections without it
            final int count = sections.size() + (entityBlas[0] != null ? 1 : 0) + (entityBlas[1] != null ? 1 : 0);
            VkAccelerationStructureBuildGeometryInfoKHR.Buffer tlasInfo = null;
            if (count > 0) {
                instances = grown(instances, count * INSTANCE_BYTES, 1L << 20, VkRtBuffer.BUILD_INPUT, true);
                if (instances != writtenInstances || upload != writtenTable) writtenSlots = 0;
                writtenInstances = instances;
                writtenTable = upload;
                for (int i = 0; i < changedSlots.size(); i++) {
                    final int slot = changedSlots.getInt(i);
                    if (slot < writtenSlots) writeSlot(slots.get(slot));
                }
                changedSlots.clear();
                for (int i = writtenSlots; i < slots.size(); i++) writeSlot(slots.get(i));
                writtenSlots = slots.size();
                int index = slots.size();
                for (int kind = 0; kind < 2; kind++) {
                    final Blas entity = entityBlas[kind];
                    if (entity == null) continue;
                    final long at = instances.mapped + index * INSTANCE_BYTES;
                    // over the next free slots
                    memPutLong(upload.mapped + index * 16L, entity.recAddress);
                    VkRtTrace.log("ENTITIES " + index + " blas=" + VkRtTrace.hex(entity.address) + " parts=" + VkRtTrace.hex(entity.recAddress) + " boxes=" + VkRtTrace.hex(entity.secondRecords)
                        + " recordBytes=" + entity.recSize);
                    memPutLong(upload.mapped + index * 16L + 8, entity.secondRecords);
                    memSet(at, 0, INSTANCE_BYTES);
                    memPutFloat(at, 1f);
                    memPutFloat(at + 20, 1f);
                    memPutFloat(at + 40, 1f);
                    memPutInt(at + 48, (index++ & (ENTITY_BIT - 1)) | ENTITY_BIT | (ENTITIES | (!VkRt.packStored() ? 0 : kind == STILL_ONES ? STILL : MOVING)) << 24);
                    memPutInt(at + 52, VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24);
                    memPutLong(at + 56, entity.address);
                }
                final VkAccelerationStructureGeometryKHR.Buffer geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
                geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR).flags(VK_GEOMETRY_OPAQUE_BIT_KHR);
                geometry.get(0).geometry().instances().sType$Default().arrayOfPointers(false).data().deviceAddress(instances.address);
                tlasInfo = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
                tlasInfo.get(0).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR).flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_BUILD_BIT_KHR)
                    .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(geometry).geometryCount(1);
                vkGetAccelerationStructureBuildSizesKHR(vk, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, tlasInfo.get(0), stack.ints(count), sizes);
                final Blas newTlas = create(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, sizes.accelerationStructureSize(), stack, pHandle);
                jobTlas = newTlas;
                // custom index = position in this TLAS
                newTlas.recSize = count * 16L;
                newTlas.recAlloc = recordArena.alloc(newTlas.recSize);
                newTlas.recAddress = recordArena.address(newTlas.recAlloc);
                copies.add(new long[] { 0, newTlas.recAlloc, newTlas.recSize });
                tlasInfo.get(0).dstAccelerationStructure(newTlas.handle);
                scratchOffsets[m] = scratchBytes;
                scratchBytes = alignUp(scratchBytes + sizes.buildScratchSize(), scratchAlign);
            }

            scratch = grown(scratch, scratchBytes + scratchAlign, 4 * MAX_VERTEX_BYTES_PER_JOB, VkRtBuffer.SCRATCH, false);
            final long scratchBase = alignUp(scratch.address, scratchAlign);
            for (int i = 0; i < m; i++) infos.get(i).scratchData().deviceAddress(scratchBase + scratchOffsets[i]);

            VkRtBuffer.check(vkResetCommandBuffer(commands, 0), "vkResetCommandBuffer");
            VkRtBuffer.check(vkBeginCommandBuffer(commands, VkCommandBufferBeginInfo.calloc(stack).sType$Default().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer");
            if (!copies.isEmpty()) {
                final VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
                for (final long[] copy : copies) {
                    region.get(0).srcOffset(copy[0]).dstOffset(recordArena.offset(copy[1])).size(copy[2]);
                    vkCmdCopyBuffer(commands, upload.buffer, recordArena.buffer(copy[1]), region);
                }
            }
            timings.begin(commands);
            if (n > 0) vkCmdBuildAccelerationStructuresKHR(commands, infos.slice(0, n), pRanges.slice(0, n));
            timings.end(commands, VkRtTimings.SECTIONS);
            if (m > n) vkCmdBuildAccelerationStructuresKHR(commands, infos.slice(n, m - n), pRanges.slice(n, m - n));
            timings.end(commands, VkRtTimings.ENTITIES);
            if (m > 0) {
                final VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
                barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_WRITE_BIT_KHR).dstAccessMask(VK_ACCESS_ACCELERATION_STRUCTURE_READ_BIT_KHR);
                vkCmdPipelineBarrier(commands, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, VK_PIPELINE_STAGE_ACCELERATION_STRUCTURE_BUILD_BIT_KHR, 0, barrier, null, null);
            }
            if (tlasInfo != null) {
                tlasInfo.get(0).scratchData().deviceAddress(scratchBase + scratchOffsets[m]);
                final VkAccelerationStructureBuildRangeInfoKHR.Buffer range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack);
                range.get(0).primitiveCount(count);
                vkCmdBuildAccelerationStructuresKHR(commands, tlasInfo, stack.pointers(range.address()));
            }
            timings.end(commands, VkRtTimings.TLAS);
            VkRtContext.barrier(commands, stack);
            VkRtBuffer.check(vkEndCommandBuffer(commands), "vkEndCommandBuffer");

            VkRtBuffer.check(vkResetFences(vk, fence), "vkResetFences");
            VkRtBuffer.check(ctx.submit(VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commands)), fence), "vkQueueSubmit");
            jobSubmitNanos = System.nanoTime();
            VkRtTrace.log("SUBMIT sections=" + n + " entities=" + (m - n) + " instances=" + count + " slots=" + slots.size() + (jobTlas == null ? "" : " tlas=" + VkRtTrace.hex(jobTlas.address) + " table=" + VkRtTrace.hex(jobTlas.recAddress))
                + " scratch=" + VkRtTrace.hex(scratchBase) + " scratchBytes=" + scratchBytes);
            jobInFlight = true;
            jobEpoch = epoch;
            jobRetired.addAll(unlinked);
            unlinked.clear();
            dirty = false;
        } finally {
            for (final Pending p : builds) release(p);
            for (final EntityPending entity : entities) release(entity);
            if (geometries != null) geometries.free();
            if (infos != null) infos.free();
            if (ranges != null) ranges.free();
            if (pRanges != null) memFree(pRanges);
        }
    }

    private static Blas create(int type, long size, MemoryStack stack, LongBuffer pHandle) {
        final Blas structure = new Blas();
        structure.size = size;
        structure.alloc = arena.alloc(size);
        VkRtBuffer.check(vkCreateAccelerationStructureKHR(vk, VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
            .buffer(arena.buffer(structure.alloc)).offset(arena.offset(structure.alloc)).size(size).type(type), null, pHandle), "vkCreateAccelerationStructureKHR");
        structure.handle = pHandle.get(0);
        structure.address = vkGetAccelerationStructureDeviceAddressKHR(vk, VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(structure.handle));
        VkRtTrace.log((type == VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR ? "TLAS+ " : "BLAS+ ") + VkRtTrace.hex(structure.address) + " size=" + size + " in " + VkRtTrace.hex(arena.address(structure.alloc)));
        return structure;
    }

    static boolean failed() {
        return failed;
    }

    static String stats() {
        if (failed) return VkRt.STOPPED;
        return String.format(Locale.ROOT, "%d sections, %dk triangles, %.0f MiB, %.2f ms", sections.size(), triangleCount / 1000,
            (blasBytes + (recordArena == null ? 0 : recordArena.usedBytes())) / 1048576.0, lastBuildMs);
    }

    static String buildTimes() {
        return timings == null ? null : timings.text();
    }

    // Starts over, what the GPU may still read is freed later
    static void retire() {
        for (final Pending p : pending.values()) release(p);
        pending.clear();
        if (ctx != null) {
            final ArrayList<Blas> structures = new ArrayList<>(unlinked);
            for (final Section section : sections.values()) structures.add(section.blas);
            structures.addAll(jobRetired);
            for (final Dead dead : graveyard) structures.add(dead.structure());
            if (jobTlas != null) structures.add(jobTlas);
            if (tlas != null) structures.add(tlas);
            for (final Blas blas : entityBlas) if (blas != null) structures.add(blas);
            final VkRtBuffer[] buffers = { upload, staging, scratch, instances };
            final VkDevice device = vk;
            final VkRtArena oldArena = arena, oldRecords = recordArena;
            final long oldFence = fence, oldPool = commandPool;
            final VkRtTimings oldTimings = timings;
            VkRtRetired.add(device, jobInFlight ? oldFence : 0, () -> {
                for (final Blas blas : structures) vkDestroyAccelerationStructureKHR(device, blas.handle, null);
                oldArena.destroy();
                oldRecords.destroy();
                for (final VkRtBuffer buffer : buffers) if (buffer != null) buffer.destroy(device);
                if (oldTimings != null) oldTimings.destroy();
                vkDestroyFence(device, oldFence, null);
                vkDestroyCommandPool(device, oldPool, null);
            });
        }
        sections.clear();
        forgetSlots();
        unlinked.clear();
        jobRetired.clear();
        graveyard.clear();
        staging = scratch = instances = upload = null;
        recordArena = null;
        jobTlas = tlas = null;
        entityBlas[0] = entityBlas[1] = null;
        dropEntityNext(0);
        dropEntityNext(1);
        stillChanges = stillChangesNext = null;
        VkRtEntities.reset();
        jobInFlight = dirty = failed = false;
        jobSections.clear();
        blasBytes = triangleCount = 0;
        timings = null;
        ctx = null;
        vk = null;
        arena = null;
    }
}
