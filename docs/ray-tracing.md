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
| `sdl-gpu/.../sdlgpu/rt/VkRtBounce.java`, `VkRtFarGrid.java`, `shaders/sdlgpu/rt/bounce.csh` | bounce light, its lists of lights |
| `sdl-gpu/.../sdlgpu/rt/VkRtSpots.java`, `VkRtStill.java`, `shaders/sdlgpu/rt/spots.csh` | stored lamp light; which entity parts stand still |
| `src/.../rendering/celeritas/RtPack.java` | what a shader pack sees (uniforms) |
| `src/.../client/gui/RayTracingOptionPages.java` | the settings page |

### Data flow

1. **Chunk builder thread**: a section is meshed; `RtBlockLight.survey` lists its light emitting blocks; `VkRt.prepareSection` decodes the mesh into triangles and hit records and collects the glowing faces (`VkRtAreaLights`) and the surfaces next to air (`VkRtBounce`), one section at a time. While a pack traces rays, sections the camera never saw are meshed too, as far as the light grids go (`AngelicaRenderSectionManager`).
2. **Client thread**, `VkRt.sectionBuilt`: takes the result and queues the section. It decodes the section itself when there is no result: with tinted glass (that asks the world), after a pack change, or with `-Dangelica.vkrt.decodeOnBuilders=false`.
3. **Once a frame**, `VkRt.frame`: one submit builds the queued BLAS and a new TLAS. The TLAS is published after its fence, so a pack always reads a finished one.
4. While the world is drawn, `RtEntities` hands the model parts to `VkRtEntities`; `VkRt.afterWorld` puts them in the next TLAS (a frame late, like the terrain).
5. Light grids: lights are gathered on the client thread, cells built on a worker thread, uploaded and published after their fence like the TLAS.
6. Bounce light: `VkRtBounce.frame` submits a few pages of cells, only while something changes.
7. Stored lamp light: `VkRtSpots.frame` submits a job before each picture, for the spots the picture before asked for.
8. `RtPack` gives the pack the published addresses as uniforms; its shaders trace with `GL_EXT_ray_query`.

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

[docs/ray-tracing](ray-tracing) has code a pack can take as it is: `rt.glsl` for the rays and the hit records, `bounce.glsl` for the bounce light, `spots.glsl` for the stored lamp light.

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
| `angelica.rt.bounce=true` | bounce light of the area lights, needs `angelica.rt.lights.area` |
| `angelica.rt.lights.area.stored=true` | the light of the area lights kept on the surfaces, needs `angelica.rt.lights.area` |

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
| `ANGELICA_RT_BOUNCE` | bounce light |
| `ANGELICA_RT_STORED_LIGHT` | stored lamp light |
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
| `angelica_rtBounce` | ivec2 | bounce light: address of the pages |
| `angelica_rtStored` | ivec2 | stored lamp light: address of its head |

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

### Bounce light

`angelica.rt.bounce=true` keeps the light of the area lights that comes back from walls, floors and ceilings. [bounce.glsl](ray-tracing/bounce.glsl) reads it: `bounceLight(position, normal)` costs a few buffer reads and no ray, for a pixel or for what a ray hit. It is for lights of power 1, multiply it like your own light of the lamps.

What a lamp gives directly is not in it as far as its `reach` goes, with this fade: `(1 - (d / reach)^4)^2`, for an aggregate at the reach of its mean light. What that fade takes away, and what comes from further, up to three times the reach, is in there: that light is weak and soft, no pixel needs a ray for it. `storedLight(position, normal)` has the direct light too, as a mean per block: enough for what a reflection meets, and it knows the shadows.

Each block of air next to a surface is a cell. It holds the light a surface in there gets from each of the six directions, so a change of a block or a lamp costs work once, not every frame. After a change the light goes on for as many bounces as anyone can see. A cell is only mixed with neighbours the air reaches, so nothing comes through a wall.

`VkRtBounce` spends `angelica.vkrt.bounce.spend` (40, 1/100 ms) a frame on it, up to three times that in a new place. A page waits until nothing near it has changed for a moment, longer each time next to something that keeps changing, like a blinking machine.

`angelica_rtBounce` points to 4096 `uvec4`, one per section around the camera, at `(x & 15) | (z & 15) << 4 | y << 8` (section coordinates, TLAS space): `xy` the address of its page (0 without one), `z` its section `x & 0xFFFF | z << 16`, to compare because the grid wraps around.

A page starts with a uint16 per block of the section, at `x | z << 4 | y << 8`: the number of its cell, `0xFFFF` without one. The cells follow after 8192 bytes, 28 uints each:

| Words | Content |
|---|---|
| 0-1 | place in the section, sides with a surface, where in the block it lies |
| 2 | bit 0: filled, bits 1-6: the air goes on to the block at +x -x +y -y +z -z |
| 3 | share of the sky seen towards +x -x +y -y +z -z, 5 bits each |
| 4-9 | bounce and far light on a surface looking to +x -x +y -y +z -z, RGB9E5 |
| 10-15 | direct light of the area lights there within their reach, a mean over the side, only for sides with a surface |
| 16-27 | for the engine: bounce light before it is smoothed, far light |

After the cells, also for the engine: the sides that have a surface, cell `| side << 12`, two to a word.

### Stored lamp light

The same lamps on the same blocks give the same light. With `angelica.rt.lights.area.stored=true` a pack looks it up on the surface instead of tracing lamps for every pixel. [spots.glsl](ray-tracing/spots.glsl) does all of it: `spotLight(...)` gives the light of the lamps and the bounce light there, for lamps of power 1, or says that the pixel has to trace itself.

A spot is a square on a surface, 1/16 to 1 block wide: the pack picks the size so that it covers 4 to 8 pixels. 8 x 8 spots are a tile, found by a hash of where it lies, which way it looks and how large its spots are. The last row and column of a tile are the first of the next one, so the four spots around a pixel are always in the same tile.

1. A pixel whose spots aren't there makes room for the tile and writes them into a list (atomics on the buffers). Until they are known, a picture or two, it takes the next larger or smaller spots, or the mean of the block from the bounce light.
2. Before the next picture `spots.csh` traces what was asked for: 256 rays a spot to the lamps its cells list, strong lamps get more of them. The rays are always the same ones, so the same lamps give the same light and nothing flickers.
3. The spots on the screen are done again all the time, a few in each picture. After a change of blocks or lamps those it can reach come first.

`VkRtSpots` gives new and changed spots `angelica.vkrt.stored.spend` (60, 1/100 ms) a picture and the others `angelica.vkrt.stored.again` (8). The table has room for 65536 tiles, 30 MB with everything else.

**What moves:** entity parts are two structures while a pack asks for this. The parts of blocks that keep still (chests, machines) are in one, mask `0x14`, and their shadows are in the stored light; they stay there while the player looks away. The others are in the other one, mask `0x24`. 128 rays from each tile on the screen find the ones with a shadow of something that moves, and their spots are done in every picture. `VkRtStill` sorts them: a part of a block that changes counts as moving until it was quiet for two seconds.

**What still needs rays of its own:** mobs, and models of blocks whose sides don't lie straight, when they are near. Trace them in a pass of their own, because code for rays slows a pass down even where no pixel uses it.

The rays can't read the pack's textures: `AtlasHoles` has a bit for each texel of the block atlas. Textures of entities are taken as solid.

`angelica_rtStored` points to:

| Bytes | Content |
|---|---|
| 0 | `uint64`: keys, a uint a tile, 8 tiles a bucket, 0: free |
| 8 | `uint64`: lights, 64 uints a tile, RGB9E5. `0xFFFFFFFF`: nobody asked, `0xFFFFFFFD`: asked for, `0xFFFFFFFE`: there is no surface |
| 16 | `uint64`: places, two `uvec4` a tile, see `spots.csh` |
| 24 | `uint64`: seen, a uint a tile: number of the picture that looked at it, write it at least every 8. Bit 31 belongs to the engine |
| 32 | `uint64`: list of spots asked for |
| 48 | buckets less one, number of this picture, size of the list less one, how many were asked for (count up when you add one) |
| 72 | float, written by the pack: light to take off every lamp, for lamps of power 1 |

### Hit records

`angelica_rtRecords` points to a table of two `uint64` per instance custom index (bits above `0x3FFFFF` are flags, `0x400000` the tinted glass), one per geometry of the section: solid quads (opaque for the rays), then cutout quads (handed back as candidates); a section without solid quads has its cutout ones first. Each quad takes twelve words; a triangle's quad is `primitive >> 1`.

| Words | Content |
|---|---|
| 0-3 | atlas uv of the four corners, `u \| v << 16`, unorm16 |
| 4-7 | their vertex colours, RGBA8 |
| 8-9 | their light, `block \| sky << 8` (0..240 each), two corners per word |
| 10 | face normal, snorm8 x y z `\| flags << 24`: bit 0 mipmapped, bits 1-2 alpha cutoff (0, 0.01, 0.1, 0.5), bit 3 cutout pass, bits 4-7 light the block gives off |
| 11 | block id of `block.properties`, `0xFFFF` without one, in the lower half. With bounce light the upper half has the mean colour of the quad's texture and tint, gamma coded, and how much of the texture is not cut out: `r \| g << 4 \| b << 8 \| there << 12`, 4 bits each |

Entities (`angelica.rt.entities=true`): instance mask `0x04` (more bits with stored lamp light, see there), custom index `| 0x800000`, not opaque. Table slot `(index & 0x3FFFFF) * 2` holds the part of each triangle (one uint per primitive), slot + 1 two `vec4` per part (minimum corner with the margin in `w`, then maximum corner), TLAS space.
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
