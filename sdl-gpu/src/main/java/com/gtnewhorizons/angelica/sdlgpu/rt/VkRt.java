package com.gtnewhorizons.angelica.sdlgpu.rt;

import com.gtnewhorizons.angelica.glsm.GLSMMatrices;
import com.gtnewhorizons.angelica.glsm.profiling.Tracy;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing;
import com.gtnewhorizons.angelica.glsm.rt.RayTracing.BlockLight;
import com.gtnewhorizons.angelica.glsm.rt.VkRtSettings;
import com.gtnewhorizons.angelica.sdlgpu.SDLGPUGate;
import com.gtnewhorizons.angelica.sdlgpu.device.Device;
import com.gtnewhorizons.retrofuturabootstrap.api.ExtensibleClassLoader;
import org.embeddedt.embeddium.impl.render.chunk.compile.ChunkBuildOutput;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.Version;
import org.lwjgl.sdl.SDLError;
import org.lwjgl.sdl.SDLProperties;

import java.io.IOException;
import java.util.List;
import java.util.function.LongSupplier;

import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.DEBUG_KEY;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.KEY;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_AREA;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_BOUNCE;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_CUTOUT_ONCE;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_DYNAMIC;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_ENTITIES;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_GLASS;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_LIGHTS;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_NONE;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_PLAIN;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_STORED;
import static com.gtnewhorizons.angelica.glsm.rt.RayTracing.PACK_TRACES;
import static org.lwjgl.sdl.SDLGPU.SDL_PROP_GPU_DEVICE_CREATE_VULKAN_OPTIONS_POINTER;
import static org.lwjgl.sdl.SDLGPU.SDL_WaitForGPUIdle;
import static org.lwjgl.sdl.SDLHints.SDL_HINT_VULKAN_LIBRARY;
import static org.lwjgl.sdl.SDLHints.SDL_ResetHint;
import static org.lwjgl.sdl.SDLHints.SDL_SetHint;

/** Ray queries on SDL GPU's Vulkan device. lwjgl-vulkan is added in arm(), so don't use org.lwjgl.vulkan in here. */
public final class VkRt {
    static final Logger LOG = LogManager.getLogger("Angelica-VKRT");
    static final String STOPPED = "stopped after an error, rebuild the scene to try again";
    private static final Tracy.ZoneId Z_SECTION = Tracy.zoneId("rtSectionBuilt");
    private static final Tracy.ZoneId Z_PREPARE = Tracy.zoneId("rtPrepareSection");
    private static final boolean ON_BUILDERS = RayTracing.on(RayTracing.BUILDERS_KEY);
    private static final Tracy.ZoneId Z_TERRAIN = Tracy.zoneId("rtTerrain");
    private static final Tracy.ZoneId Z_AREA = Tracy.zoneId("rtAreaLights");
    private static final Tracy.ZoneId Z_BOUNCE = Tracy.zoneId("rtBounce");
    private static final Tracy.ZoneId Z_SPOTS = Tracy.zoneId("rtStoredLight");
    private static final Tracy.ZoneId Z_LIGHTS = Tracy.zoneId("rtLights");
    private static final Tracy.ZoneId Z_ENTITIES = Tracy.zoneId("rtEntities");
    private static final Tracy.ZoneId Z_PUMP = Tracy.zoneId("rtPump");

    static {
        // JVM arguments win over the saved settings
        VkRtSettings.load();
    }
    private static volatile int pack;
    private static boolean worldFresh = true;
    private static boolean reloadWanted;

    private static boolean armChecked;
    private static boolean armed;
    private static String shimPath;
    private static String problem;
    private static String selfTest;
    private static boolean deviceHasOptions;
    private static long devicesSeenBefore;
    private static volatile VkRtContext context;
    private static volatile String gpuName;
    private static volatile String driverName;
    private static long sdlDevice;
    private static BlockLight game;

    private VkRt() {}

    // Null until the self-test passed
    public static VkRtContext context() {
        return context;
    }

    public static String gpuName() {
        return gpuName;
    }

    public static String driverName() {
        return driverName;
    }

    public static boolean active() {
        return context != null;
    }

    static long sdlDevice() {
        return sdlDevice;
    }

    static BlockLight game() {
        return game;
    }

    static int mode() {
        return pack;
    }

    static boolean packTraces() {
        return (pack & PACK_TRACES) != 0;
    }

    static boolean packGlass() {
        return (pack & PACK_GLASS) != 0;
    }

    static boolean packEntities() {
        return (pack & PACK_ENTITIES) != 0;
    }

    static boolean packArea() {
        return (pack & PACK_AREA) != 0;
    }

    static boolean packBounce() {
        return (pack & PACK_BOUNCE) != 0;
    }

    static boolean packStored() {
        return (pack & PACK_STORED) != 0;
    }

    static boolean cutoutOnce() {
        return (pack & PACK_CUTOUT_ONCE) != 0;
    }

    // F3 screen
    public static void debugLines(List<String> out) {
        if (!Boolean.getBoolean(DEBUG_KEY) || context == null) return;
        out.add("Ray tracing: " + packName(pack));
        debugLine(out, "terrain", PACK_TRACES);
        final String times = buildTimes();
        if (times != null) out.add("RT per frame: " + times);
        debugLine(out, "lights", PACK_LIGHTS);
        debugLine(out, "area lights", PACK_AREA);
        debugLine(out, "bounce light", PACK_BOUNCE);
        debugLine(out, "stored light", PACK_STORED);
        debugLine(out, "entities", PACK_ENTITIES);
        debugLine(out, "moving lights", PACK_DYNAMIC);
    }

    private static void debugLine(List<String> out, String name, int part) {
        final String stats = stats(part);
        if (stats != null) out.add("RT " + name + ": " + stats);
    }

    public static String stats(int part) {
        if (context == null || !packTraces() || (pack & part) == 0) return null;
        return switch (part) {
            case PACK_TRACES -> VkRtTerrain.stats();
            case PACK_LIGHTS -> VkRtLights.stats();
            case PACK_AREA -> VkRtAreaLights.stats();
            case PACK_BOUNCE -> VkRtBounce.stats();
            case PACK_STORED -> VkRtSpots.stats();
            case PACK_ENTITIES -> VkRtEntities.stats();
            case PACK_DYNAMIC -> VkRtDynamicLights.stats();
            default -> null;
        };
    }

    // For bug reports, in English
    public static String report() {
        final Device device = SDLGPUGate.device();
        final VkRtContext rt = context;
        return "GPU: " + gpuName + ", " + driverName + ", driver " + (device.getDriverInfo().isEmpty() ? device.getDriverVersion() : device.getDriverInfo())
            + "\nRay tracing: " + (!RayTracing.requested() ? "off" : rt != null ? "on, " + (rt.ownQueue ? "own queue" : "queue shared with SDL") : "unavailable" + (problem == null ? "" : ", " + problem))
            + (selfTest == null ? "" : "\nSelf-test: " + selfTest);
    }

    public static String buildTimes() {
        return context == null || !packTraces() ? null : VkRtTerrain.buildTimes();
    }

    private static boolean packDynamic() {
        return packTraces() && (pack & PACK_DYNAMIC) != 0;
    }

    private static boolean lightGrid() {
        return lightGrid(pack);
    }

    private static boolean lightGrid(int mode) {
        return (mode & PACK_TRACES) != 0 && (mode & PACK_LIGHTS) != 0;
    }

    // Addresses are 0 while there is nothing to trace
    public static long packTlas() {
        return context != null && packTraces() ? VkRtTerrain.tlasAddress() : 0;
    }

    public static long packRecords() {
        return context != null && packTraces() ? VkRtTerrain.tableAddress() : 0;
    }

    // Null while no grid matches the TLAS
    private static VkRtLights.Grid packGrid() {
        return context != null && (pack & PACK_LIGHTS) != 0 ? VkRtLights.grid() : null;
    }

    // 16 bytes per light: centre, then level | share << 4 | rgb << 8
    public static long packLights() {
        final VkRtLights.Grid grid = packGrid();
        return grid == null ? 0 : grid.buffer().address;
    }

    // One uint per cell: first light << 6 | count
    public static long packLightCells() {
        final VkRtLights.Grid grid = packGrid();
        return grid == null ? 0 : grid.buffer().address + grid.cells();
    }

    // One uint per light, 0xFFFF without an id
    public static long packLightIds() {
        final VkRtLights.Grid grid = packGrid();
        return grid == null ? 0 : grid.buffer().address + grid.ids();
    }

    public static int packLightGridX() {
        final VkRtLights.Grid grid = packGrid();
        return grid == null ? 0 : grid.minX() - grid.originX();
    }

    public static int packLightGridZ() {
        final VkRtLights.Grid grid = packGrid();
        return grid == null ? 0 : grid.minZ() - grid.originZ();
    }

    public static int packLightCount() {
        final VkRtLights.Grid grid = packGrid();
        return grid == null ? 0 : grid.lights();
    }

    // Null while no list matches the TLAS
    private static VkRtAreaLights.Grid packAreaGrid() {
        return context != null && packArea() ? VkRtAreaLights.grid() : null;
    }

    // 48 bytes per light, see VkRtAreaLights
    public static long packAreaLights() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.buffer().address;
    }

    // First index, count, first aggregate, aggregate count
    public static long packAreaCells() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.buffer().address + grid.cells();
    }

    public static long packAreaIndices() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.buffer().address + grid.indices();
    }

    // 64 bytes each, see VkRtAreaGrid
    public static long packAreaAggregates() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.buffer().address + grid.aggregates();
    }

    public static int packAreaAggregateCount() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.aggregateCount();
    }

    public static int packAreaCount() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.lights();
    }

    public static int packAreaGridX() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.minX() - grid.originX();
    }

    public static int packAreaGridZ() {
        final VkRtAreaLights.Grid grid = packAreaGrid();
        return grid == null ? 0 : grid.minZ() - grid.originZ();
    }

    // Pages of the bounce light, see VkRtBounce
    public static long packBounceLight() {
        return context != null && packBounce() ? VkRtBounce.address() : 0;
    }

    // Head of the stored lamp light, see VkRtSpots
    public static long packStoredLight() {
        return context != null && packStored() ? VkRtSpots.address() : 0;
    }

    // 16 bytes per light, like packLights
    public static long packDynamicLights() {
        return context != null && packDynamic() ? VkRtDynamicLights.address() : 0;
    }

    public static int packDynamicLightCount() {
        return context != null && packDynamic() ? VkRtDynamicLights.count() : 0;
    }

    // The TLAS is in blocks, minus (packOriginX, 0, packOriginZ)
    public static int packOriginX() {
        return VkRtTerrain.originX();
    }

    public static int packOriginZ() {
        return VkRtTerrain.originZ();
    }

    // True once when the kept sections have to be meshed again for the new mode
    public static boolean takeTerrainReload() {
        final boolean wanted = reloadWanted;
        reloadWanted = false;
        return wanted;
    }

    // Modes share nothing, start over
    private static void pack(int now) {
        if (now == pack) return;
        final int before = pack;
        pack = now;
        VkRtTrace.log("PACK 0x" + Integer.toHexString(before) + " -> 0x" + Integer.toHexString(now) + ", " + gpuName + ", " + driverName);
        if (context == null) return;
        if ((now ^ before) == PACK_STORED && (now & PACK_TRACES) != 0) {
            // everything else stays as it is
            VkRtSpots.retire();
            VkRtTerrain.dropEntities();
            return;
        }
        retire();
        if ((now & PACK_TRACES) != 0 && !worldFresh) reloadWanted = true;
        LOG.info("pack: {}, was {}: ray tracing starts over{}", packName(now), packName(before),
            (now & PACK_TRACES) == 0 ? ", nothing runs until a pack that traces" : reloadWanted ? ", terrain reload asked for" : "");
    }

    private static void retire() {
        VkRtSpots.retire();
        VkRtBounce.retire();
        VkRtTerrain.retire();
        VkRtLights.retire();
        VkRtAreaLights.retire();
        VkRtDynamicLights.retire();
    }

    private static String packName(int mode) {
        if (mode == PACK_NONE) return "no shader pack";
        if (mode == PACK_PLAIN) return "a shader pack without ray tracing";
        return "a shader pack that traces" + ((mode & PACK_LIGHTS) != 0 ? ", with the light grid" : "")
            + ((mode & PACK_GLASS) != 0 ? ", with the tinted glass" : "") + ((mode & PACK_ENTITIES) != 0 ? ", with the entities" : "")
            + ((mode & PACK_AREA) != 0 ? ", with the area lights" : "") + ((mode & PACK_BOUNCE) != 0 ? ", with bounce light" : "") + ((mode & PACK_STORED) != 0 ? ", with stored lamp light" : "")
            + ((mode & PACK_DYNAMIC) != 0 ? ", with the moving lights" : "");
    }

    public static int frameNumber() {
        return VkRtTerrain.frameNumber();
    }

    // Sections meshed before the next frame belong to the new pack
    public static boolean surveyLights(int mode) {
        return context != null && lightGrid(mode);
    }

    // Chunk builder thread. Null: left to the client thread
    public static Object prepareSection(ChunkBuildOutput output, BlockLight light) {
        if (context == null || !ON_BUILDERS || !packTraces() || light.pack() != pack) return null;
        Tracy.beginZone(Z_PREPARE);
        try {
            return VkRtTerrain.prepare(output, light);
        } finally {
            Tracy.endZone();
        }
    }

    public static void sectionBuilt(ChunkBuildOutput output, BlockLight light) {
        if (context == null) return;
        game = light;
        pack(light.pack());
        if (!packTraces()) return;
        Tracy.beginZone(Z_SECTION);
        VkRtTerrain.sectionBuilt(output, light);
        if (lightGrid()) VkRtLights.sectionBuilt(output.render, light.emitters(output), light.emitterIds(output));
        Tracy.endZone();
    }

    public static void worldGone() {
        worldFresh = true;
        if (context == null) return;
        if (VkRtTerrain.failed() || VkRtLights.failed() || VkRtAreaLights.failed() || VkRtBounce.failed() || VkRtSpots.failed()) {
            // every section gets meshed again, a good time for another try
            retire();
            return;
        }
        VkRtTerrain.worldGone();
        if (lightGrid()) VkRtLights.worldGone();
        VkRtAreaLights.worldGone();
        VkRtBounce.worldGone();
        VkRtSpots.worldGone();
    }

    public static void frame(int frame, BlockLight light, double cameraX, double cameraY, double cameraZ) {
        if (context == null) return;
        game = light;
        VkRtRetired.frame();
        pack(light.pack());
        worldFresh = false;
        if (!packTraces()) return;
        final boolean fresh = frame != VkRtTerrain.frameNumber();
        Tracy.beginZone(Z_TERRAIN);
        VkRtTerrain.frame(frame, cameraX, cameraY, cameraZ);
        Tracy.endZone();
        if (!fresh) return;
        if (packEntities()) VkRtEntities.begin();
        Tracy.beginZone(Z_AREA);
        if (packArea()) VkRtAreaLights.frame(cameraX, cameraY, cameraZ);
        Tracy.endZone();
        Tracy.beginZone(Z_BOUNCE);
        if (packBounce()) VkRtBounce.frame(cameraX, cameraY, cameraZ);
        Tracy.endZone();
        Tracy.beginZone(Z_SPOTS);
        if (packStored()) VkRtSpots.frame();
        Tracy.endZone();
        Tracy.beginZone(Z_LIGHTS);
        if (lightGrid()) VkRtLights.frame(cameraX, cameraY, cameraZ);
        Tracy.endZone();
        if (packDynamic()) VkRtDynamicLights.frame(light);
    }

    // Entities of this frame go into the next TLAS
    public static void afterWorld() {
        if (context == null || !packEntities()) return;
        Tracy.beginZone(Z_ENTITIES);
        VkRtEntities.finish(GLSMMatrices.getModelViewMatrix());
        Tracy.endZone();
        Tracy.beginZone(Z_PUMP);
        VkRtTerrain.pump();
        Tracy.endZone();
    }

    // Stands in for SDL_CreateGPUDeviceWithProperties. Logs to fml-junk-earlystartup.log, deviceCreated repeats it
    public static long createDevice(int props, String driver, boolean storageWrites, LongSupplier plain) {
        if (!RayTracing.requested() || !"vulkan".equalsIgnoreCase(driver) || !arm()) return plain.getAsLong();

        long device;
        try {
            devicesSeenBefore = VkRtShim.devicesSeen();
            device = VkRtDeviceOptions.create(props, storageWrites);
        } catch (Throwable t) {
            // a broken lwjgl-vulkan is the same as none
            armed = false;
            unavailable(t.toString());
            try {
                VkRtShim.setEnabled(false);
            } catch (Throwable ignored) {
                // the hint reset is enough
            }
            SDL_ResetHint(SDL_HINT_VULKAN_LIBRARY);
            SDLProperties.SDL_ClearProperty(props, SDL_PROP_GPU_DEVICE_CREATE_VULKAN_OPTIONS_POINTER);
            return plain.getAsLong();
        }
        if (device != 0) {
            deviceHasOptions = true;
            return device;
        }

        // Again without the shim
        final String error = SDLError.SDL_GetError();
        VkRtShim.setEnabled(false);
        SDL_ResetHint(SDL_HINT_VULKAN_LIBRARY);
        device = plain.getAsLong();
        if (device != 0) {
            armed = false;
            unavailable("SDL found no Vulkan device for the ray query options (" + error + ")");
        } else {
            // not our problem, the caller tries other settings
            VkRtShim.setEnabled(true);
            SDL_SetHint(SDL_HINT_VULKAN_LIBRARY, shimPath);
        }
        return device;
    }

    private static synchronized boolean arm() {
        if (armChecked) return armed;
        armChecked = true;
        try {
            if (!VkRtShim.supported()) {
                unavailable("the Vulkan shim is only built for Linux and Windows x86_64");
            } else {
                if (VkRt.class.getResource("/org/lwjgl/vulkan/VK10.class") == null) addLwjglVulkan();
                final String path = VkRtShim.load(VkRtContext.realLoader());
                if (SDL_SetHint(SDL_HINT_VULKAN_LIBRARY, path)) {
                    shimPath = path;
                    armed = true;
                    LOG.debug("Vulkan shim armed: {}", path);
                } else {
                    unavailable("SDL refused the Vulkan library hint (is SDL_VULKAN_LIBRARY set?)");
                }
            }
        } catch (Throwable t) {
            unavailable(t.toString());
        }
        return armed;
    }

    // lwjgl3ify doesn't ship it. It has to come from the loader of the other LWJGL classes, the game asks that one for them
    private static void addLwjglVulkan() throws IOException {
        final String built = Version.VERSION_MAJOR + "." + Version.VERSION_MINOR + "." + Version.VERSION_REVISION;
        if (!Version.getVersion().startsWith(built)) {
            throw new IOException("this jar has lwjgl-vulkan " + built + " but the game runs LWJGL " + Version.getVersion());
        }
        if (!(Version.class.getClassLoader() instanceof ExtensibleClassLoader loader)) {
            throw new IOException("lwjgl-vulkan is not on the classpath");
        }
        loader.addURL(VkRtShim.extract("/natives/vkrt/lwjgl-vulkan.jar", "lwjgl-vulkan.jar", "this jar was built without lwjgl-vulkan").toURI().toURL());
    }

    private static void unavailable(String why) {
        problem = why;
        LOG.info("Ray tracing unavailable: {}", why);
    }

    public static void deviceCreated(long device, String driver, String gpu) {
        gpuName = gpu;
        driverName = driver;
        if (!RayTracing.requested()) return;
        if (!deviceHasOptions) {
            if (problem == null) problem = "the " + driver + " driver is in use, it needs vulkan";
            LOG.warn("Ray tracing requested (-D{}=true) but unavailable: {}. Continuing on plain SDL GPU.", KEY, problem);
            return;
        }
        try {
            final VkRtShim.Info info = VkRtShim.info();
            if (info.devicesSeen() == devicesSeenBefore) {
                problem = "SDL did not create its device through the shim, a Vulkan loader was already loaded";
                LOG.warn("No ray tracing: {}. Continuing on plain SDL GPU.", problem);
                return;
            }
            if (info.status() != VkRtShim.STATUS_ON) {
                problem = VkRtShim.describe(info.status());
                LOG.warn("No ray tracing on {}: {}. Continuing on plain SDL GPU.", gpu, problem);
                return;
            }
            final VkRtContext adopted = VkRtContext.adopt(info);
            LOG.info("Ray query device: gpu={}, queue family {}, {}, shim={}", gpu, adopted.queueFamily, adopted.ownQueue ? "own queue (index 1)" : "queue shared with SDL", shimPath);
            selfTest = VkRtSelfTest.run(device, adopted);
            if (selfTest.startsWith("PASS")) {
                sdlDevice = device;
                context = adopted;
            }
        } catch (Throwable t) {
            selfTest = "FAIL: " + t;
            LOG.error("self-test {}", selfTest, t);
        }
    }

    public static void deviceDestroying() {
        if (context != null) {
            SDL_WaitForGPUIdle(sdlDevice);
            retire();
            VkRtRetired.freeAll();
            VkRtBounce.destroy();
            VkRtSpots.destroy();
        }
        context = null;
        deviceHasOptions = false;
    }
}
