# Ray tracing on the SDL GPU renderer

## How it works

SDL GPU gives no access to its Vulkan device and can only turn on the core features of Vulkan, not ray queries. SDL 3.4.14 does not even enable the extensions it is asked for.
So Angelica hands SDL a small native library in place of the Vulkan loader (`SDL_HINT_VULKAN_LIBRARY`): the shim.

* It forwards every call to the real Vulkan loader.
* On `vkCreateDevice` it adds `VK_KHR_acceleration_structure`, `VK_KHR_ray_query`, `VK_KHR_deferred_host_operations`, their features, and a second queue in SDL's queue family.
* It keeps the device and its queue family so the Java side can build acceleration structures with LWJGL's Vulkan bindings.

If the GPU lacks something, the shim creates the device exactly as SDL asked and ray tracing reports itself unavailable.

Code:

| Where | What |
|---|---|
| `sdl-gpu/src/main/native/vkrt/vkrt_shim.c` | the shim (C, no Vulkan headers needed) |
| `sdl-gpu/.../sdlgpu/rt/VkRtShim.java` | loads the shim, gives it the real loader |
| `glsm/.../glsm/rt/RayTracing.java`, `RayTracingEngine.java` | what the game side shares with the engine; reached through `SDLGPUGate.rayTracing()` |
| `glsm/.../glsm/rt/VkRtSettings.java` | settings saved by the Raytracing page |
| `sdl-gpu/.../sdlgpu/rt/VkRt.java`, `VkRtEngine.java` | entry point, status; the engine behind the gate |
| `sdl-gpu/.../sdlgpu/rt/VkRtSelfTest.java` | one triangle, three rays, run once at start |
| `sdl-gpu/.../sdlgpu/rt/VkRtTerrain.java` | BLAS per chunk section, TLAS, hit records |
| `sdl-gpu/.../sdlgpu/rt/VkRtEntities.java` | entity BLAS |
| `src/.../rendering/celeritas/RtEntityAtlas.java` | entity textures for the hits |
| `sdl-gpu/.../sdlgpu/rt/VkRtLights.java`, `VkRtAreaLights.java`, `VkRtDynamicLights.java` | light grid, area lights, moving lights |
| `src/.../rendering/celeritas/RtPack.java` | what a shader pack sees (uniforms) |
| `src/.../client/gui/RayTracingOptionPages.java` | the settings page |

### Data flow

1. **Chunk builder thread**: a section is meshed; `RtBlockLight.survey` lists its light emitting blocks; `VkRt.prepareSection` decodes the mesh into triangles and hit records and collects the glowing faces (`VkRtAreaLights`), one section at a time. While a pack traces rays, sections the camera never saw are meshed too, as far as the light grids go (`AngelicaRenderSectionManager`).
2. **Client thread**, `VkRt.sectionBuilt`: takes the result and queues the section. It decodes the section itself when there is no result: with tinted glass (that asks the world), after a pack change, or with `-Dangelica.vkrt.decodeOnBuilders=false`.
3. **Once a frame**, `VkRt.frame`: one submit builds the queued BLAS and a new TLAS. The TLAS is published after its fence, so a pack always reads a finished one.
4. While the world is drawn, `RtEntities` hands the model parts to `VkRtEntities`; `VkRt.afterWorld` puts them in the next TLAS (a frame late, like the terrain).
5. Light grids: lights are gathered on the client thread, cells built on a worker thread, uploaded and published after their fence like the TLAS.
6. `RtPack` gives the pack the published addresses as uniforms; its shaders trace with `GL_EXT_ray_query`.

**Queue**: all of these submits go to SDL's own queue, between two pictures. The shim makes a second queue too (`-Dangelica.vkrt.queue=own` uses it), but changing between queues costs the GPU more than these small jobs do. What a submit writes, the next picture may read without waiting for a fence.

**Lifetime**: a replaced structure stays alive `KEEP_FRAMES` frames (one more than SDL can have in flight), since SDL may still have frames in flight that trace it. When the world goes away (`VkRt.worldGone`), everything goes to that graveyard at once and an `epoch` stops a build in flight from publishing. When the pack asks for something else (`VkRt.pack`), each part hands over all it owns to `VkRtRetired`, which frees it as many frames later and after the running build. Waiting for the GPU is not enough: the frame being drawn already has the addresses in commands it has not submitted.

**Threads**: client thread unless a class says otherwise; the chunk builders survey lights and decode sections, each light grid (point and area) has its own worker thread, and one thread makes memory blocks before they are needed (`VkRtArena`).

## Build

Needs JDK 25 like Angelica, plus a C compiler: `cc` on Linux x86_64, MinGW-w64 `gcc` on Windows x86_64 (for example from MSYS2, on the `PATH`). Set `CC` to use another one with the same options, like `clang`.
The jar only has the shim of the system it was built on. For one jar that works on both, build with

```
./gradlew assemble -PvkrtAllPlatforms=true
```

This needs no C compiler: Gradle downloads [Zig](https://ziglang.org/) (up to 100 MB, once) and builds both shims with it, on Linux or Windows x86_64. If that fails, the build fails.
CI and releases always build this way (`CI` is set); `-PvkrtAllPlatforms=false` turns it off. The Zig version and checksums are in `buildSrc/src/main/kotlin/VkrtShims.kt`.
Otherwise:

```
./gradlew assemble
```

The jar to install is `build/libs/angelica-<version>.jar`, the one without a suffix. `./gradlew :test :sdl-gpu:test` runs the unit tests; `./gradlew build` also runs the OpenGL tests, which need a display and `xrandr`.

The Gradle task `:sdl-gpu:buildVkrtShim` (`buildVkrtShims` for all platforms) compiles the shim into the jar.
Without a C compiler the normal build still works, but ray tracing says "this jar was built without the Vulkan shim".

## Turn it on

From the sources, one command starts a client with SDL GPU and ray tracing on (packs go in `run/client/shaderpacks`):

```
./gradlew runClient25 -Dangelica.vkrt=true
```

In a normal instance:

1. Video settings > Renderer: SDL GPU (Vulkan driver). Restart.
2. Video settings > Raytracing (SDL Only): enable Ray Tracing. Restart.
3. Load a shader pack that asks for ray tracing.

The page shows the GPU, what the pack asks for, what the engine holds and what its builds cost per frame (Tracy has the same as `rt.*` plots). It can also reload the pack and rebuild the scene.
The log has one line from the self-test: `self-test PASS` means ray queries work on this GPU.

Settings are saved in `config/angelica-vkrt.properties`. A `-Dangelica.vkrt...=` JVM argument overrides the file.

It needs the `angelica-lwjgl-vulkan` jar in the mods folder, same as the Vulkan renderer. Without it the log says so and ray tracing stays off.

## For shader packs

[docs/ray-tracing](ray-tracing) has code a pack can take as it is: `rt.glsl` for the rays and the hit records.

### Asking for it

In `shaders.properties`:

| Key | Gives |
|---|---|
| `angelica.rt=true` | the terrain TLAS and its hit records |
| `angelica.rt.entities=true` | entities in the TLAS |
| `angelica.rt.glass=true` | tinted glass in the TLAS |
| `angelica.rt.lights=true` | the block light grid |
| `angelica.rt.lights.area=true` | area lights (emissive faces) |
| `angelica.rt.lights.dynamic=true` | lights that move: held torches, dropped items, burning mobs |
| `angelica.rt.lights.ids=...` | ids of `block.properties` that count as lights too: `id` or `id-id`, with `:level` for less than 15 |

The player can turn entities and glass off on the Raytracing page.

### Defines

`ANGELICA_RT` is defined when ray queries are up. Write a fallback for when it is not: other loaders, OpenGL, no RT GPU.
The others come with it and say what this build can give to a pack that asks:

| Define | What |
|---|---|
| `ANGELICA_RT_VERSION` | a number, 1 now. It goes up when something packs already read changes: hit records, light buffers, uniforms. New things get their own define instead |
| `ANGELICA_RT_ENTITIES`, `ANGELICA_RT_GLASS` | entities, tinted glass |
| `ANGELICA_RT_ENTITY_TEXTURES` | the colour of entities: `angelica_rtEntityAtlas` and the looks in their records |
| `ANGELICA_RT_LIGHTS`, `ANGELICA_RT_LIGHT_IDS`, `ANGELICA_RT_LIGHT_AGGREGATES` | the light grid, `angelica.rt.lights.ids`, folded lights in it |
| `ANGELICA_RT_AREA_LIGHTS`, `ANGELICA_RT_AREA_AGGREGATES` | area lights, folded ones |
| `ANGELICA_RT_DYNAMIC_LIGHTS` | moving lights |

### Uniforms

Addresses are 64 bit device addresses passed as `ivec2` (low word first), 0 while there is nothing to trace.

| Uniform | Type | What |
|---|---|---|
| `angelica_rtTlas` | ivec2 | address of the TLAS |
| `angelica_rtRecords` | ivec2 | table of hit record addresses, two per instance custom index |
| `angelica_rtCamera` | vec3 | camera position in the TLAS's space |
| `angelica_dimension` | int | dimension id |
| `angelica_rtEntityAtlas` | sampler2D | textures of the entities in the TLAS, in fullscreen passes and their compute shaders |
| `angelica_rtLights`, `angelica_rtLightCells`, `angelica_rtLightIds` | ivec2 | light grid buffers |
| `angelica_rtLightGrid`, `angelica_rtLightGridSize`, `angelica_rtLightCount` | vec4, ivec3, int | light grid layout |
| `angelica_rtAreaLights`, `angelica_rtAreaCells`, `angelica_rtAreaIndices`, `angelica_rtAreaAggregates` | ivec2 | area light buffers |
| `angelica_rtDynLights`, `angelica_rtDynLightCount` | ivec2, int | moving lights and their number, 64 at most |
| `angelica_rtAreaGrid`, `angelica_rtAreaGridSize`, `angelica_rtAreaCount`, `angelica_rtAreaAggregateCount` | vec4, ivec3, int | area light layout |

### Lights

Both grids start at `Grid.xyz` (TLAS space), `Grid.w` is the size of a cell in blocks. The cell of a position:

```glsl
ivec3 c = ivec3(floor((tlasPos - grid.xyz) / grid.w));
int cell = c.x + gridSize.x * (c.z + gridSize.z * c.y);
```

**Light grid** (`angelica.rt.lights`)

| Buffer | Content |
|---|---|
| `LightCells` | a uint per cell: first light `<< 6 \| count` |
| `Lights` | 16 bytes per light: centre, then `level \| share << 4 \| rgb << 8`; `share` / 15 of the light takes the colour |
| `LightIds` | a uint per light: block id, `0xFFFF` without one |

A cell that is too full ends with aggregates, bit 31 set in their id word: `lights << 24 | radius in 1/8 block << 16 | power`, a half float that counts lights of its level.

**Area lights** (`angelica.rt.lights.area`)

| Buffer | Content |
|---|---|
| `AreaCells` | uvec4 per cell: first index, count, first aggregate, aggregate count |
| `AreaIndices` | a uint per listed light, the strongest first |
| `AreaLights` | 3 uvec4 per light: centre and `reach \| intensity << 8 \| id << 16`; half edge U and `rgb \| flags << 24`; half edge V and power |
| `AreaAggregates` | 4 uvec4: centre and power; box min and `rgb \| lights << 24`; box max and power lit by block level; mean normal |

Flags: 1 lit by the block's level, 2 two sided. Colours are `pow(linear, 1 / 2.2)`, their brightest channel is 1.

Power is area x intensity x luminance of the colour, the sum of all the faces a light or an aggregate stands for. Divide it by the luminance before you multiply with the colour. A light is in the lists up to `reach` blocks away, so let it fade out until there.

A ray to every listed light is far too many. Give the strongest few a ray each and share one more among the others, a different one for each of 8x8 pixels, then take the mean of those pixels. What a pixel aims at depends on where a light is, never on its index: that changes each time the lists are built.
Ask only for the grid you use. The block light grid also makes every rebuilt section look through its blocks.

**Moving lights** (`angelica.rt.lights.dynamic`)

`angelica_rtDynLights` holds `angelica_rtDynLightCount` lights of 16 bytes, the same as `Lights`. There are no cells, a pack goes through all of them. They are written each frame, where the entity is drawn.
A light sits at the eyes of who carries it, so trace its rays against the terrain only (mask `0x01`) or the carrier shades it.
The sources are those of Angelica's dynamic lights (`enableDynamicLights` in the config), also when the video setting is off. While a pack asks for them, the game's own dynamic lighting stays off.

### Hit records

`angelica_rtRecords` points to a table of two `uint64` per instance custom index (bits above `0x3FFFFF` are flags, `0x400000` the tinted glass), one per geometry of the section: solid quads (opaque for the rays), then cutout quads (handed back as candidates); a section without solid quads has its cutout ones first. Each quad takes twelve words; a triangle's quad is `primitive >> 1`.

| Words | Content |
|---|---|
| 0-3 | atlas uv of the four corners, `u \| v << 16`, unorm16 |
| 4-7 | their vertex colours, RGBA8 |
| 8-9 | their light, `block \| sky << 8` (0..240 each), two corners per word |
| 10 | face normal, snorm8 x y z `\| flags << 24`: bit 0 mipmapped, bits 1-2 alpha cutoff (0, 0.01, 0.1, 0.5), bit 3 cutout pass, bits 4-7 light the block gives off |
| 11 | block id of `block.properties`, `0xFFFF` without one, in the lower half. Mask the upper half out, it is not part of the id |

Entities (`angelica.rt.entities=true`): instance mask `0x04`, custom index `| 0x800000`, not opaque. Table slot `(index & 0x3FFFFF) * 2` holds the part of each triangle (one uint per primitive), slot + 1 two `vec4` per part (minimum corner with the margin in `w`, then maximum corner), TLAS space.
After the boxes come two `uvec4` per quad, its look. `w` of the first maximum corner is the number of parts, so the look of a triangle starts at vec4 `2 * (parts + (primitive >> 1))`:

| Words | Content |
|---|---|
| 0-3 | uv of the four corners in `angelica_rtEntityAtlas`, `u \| v << 16`, unorm16 |
| 4 | colour the part is drawn with, RGBA8 |
| 5 | `block \| sky << 8` light, `1 << 16` when it has a texture |
| 6 | face normal, snorm8 x y z |
| 7 | 0 |

The triangles are corners 0 1 2 and 0 2 3. The game's round shadows are off while a pack has entities. Entities need `enableEntityBatching`, which is on by default. Only parts drawn by `ModelRenderer` are there: held and dropped items, and mods that draw their entities some other way, are not.

### Constant arrays crash AMD on Windows

AMD's driver 26.12.1 can mix up two constant arrays of one shader. An index read from one of them is then wrong and the GPU crashes.
Work the values out instead, like `rtCorners` and `rtAlphaCutoff` in [rt.glsl](ray-tracing/rt.glsl).

### Using the TLAS

The TLAS is not bound as a descriptor. Build it from its address, and read a sampler uniform inside that expression,
or glslang turns the constructor into an unbound variable (the shader compiler stops with a message if that happens):

```glsl
#extension GL_EXT_ray_query : require
#extension GL_ARB_gpu_shader_int64 : require

accelerationStructureEXT tlas = accelerationStructureEXT(
    packUint2x32(uvec2(angelica_rtTlas)) + uint64_t(textureSize(gtexture, 0).x & 0));
```

## Contributing

* Testing on AMD or Intel GPUs: paste what Report > Copy on the Raytracing page gives you, with a pack that traces.
* Keep RT code behind the switch: with ray tracing off, nothing may change.
