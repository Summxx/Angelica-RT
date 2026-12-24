# Ray tracing on the SDL GPU renderer

## How it works

SDL GPU (SDL 3.4) gives no access to its Vulkan device and does not enable the ray tracing extensions.
So the fork hands SDL a small native library in place of the Vulkan loader (`SDL_HINT_VULKAN_LIBRARY`): the shim.

* It forwards every call to the real Vulkan loader.
* On `vkCreateDevice` it adds `VK_KHR_acceleration_structure`, `VK_KHR_ray_query`, `VK_KHR_deferred_host_operations`, their features, and a second queue in SDL's queue family.
* It keeps the device and queue handles so the Java side can build acceleration structures with LWJGL's Vulkan bindings.

If the GPU lacks something, the shim creates the device exactly as SDL asked and ray tracing reports itself unavailable.

Code:

| Where | What |
|---|---|
| `sdl-gpu/src/main/native/vkrt/vkrt_shim.c` | the shim (C, no Vulkan headers needed) |
| `sdl-gpu/.../sdlgpu/rt/VkRtShim.java` | loads the shim, gives it the real loader |
| `glsm/.../glsm/rt/RayTracing.java`, `RayTracingEngine.java` | what the game side shares with the engine; reached through `SDLGPUGate.rayTracing()` |
| `glsm/.../glsm/rt/VkRtSettings.java` | settings saved by the Ray Tracing Dev page |
| `sdl-gpu/.../sdlgpu/rt/VkRt.java`, `VkRtEngine.java` | entry point, status; the engine behind the gate |
| `sdl-gpu/.../sdlgpu/rt/VkRtSelfTest.java` | one triangle, three rays, run once at start |
| `sdl-gpu/.../sdlgpu/rt/VkRtTerrain.java` | BLAS per chunk section, TLAS, hit records |
| `sdl-gpu/.../sdlgpu/rt/VkRtEntities.java` | entity BLAS |
| `src/.../rendering/celeritas/RtEntityAtlas.java` | entity textures for the hits |
| `sdl-gpu/.../sdlgpu/rt/VkRtLights.java`, `VkRtAreaLights.java` | light grid, area lights |
| `src/.../rendering/celeritas/RtPack.java` | what a shader pack sees (uniforms) |
| `src/.../client/gui/RayTracingOptionPages.java` | the settings page |

### Data flow

1. **Chunk builder thread**: a section is meshed; `RtBlockLight.survey` lists its light emitting blocks.
2. **Client thread**, `VkRt.sectionBuilt`: `VkRtTerrain` decodes the mesh into triangles and hit records (and hands glowing faces to `VkRtAreaLights`), then queues the section.
3. **Once a frame**, `VkRt.frame`: one submit on the ray tracing queue builds the queued BLAS and a new TLAS. The TLAS is published after its fence, so a pack always reads a finished one.
4. While the world is drawn, `RtEntities` hands the model parts to `VkRtEntities`; `VkRt.afterWorld` puts them in the next TLAS (a frame late, like the terrain).
5. Light grids: lights are gathered on the client thread, cells built on a worker thread, uploaded and published after their fence like the TLAS.
6. `RtPack` gives the pack the published addresses as uniforms; its shaders trace with `GL_EXT_ray_query`.

**Lifetime**: a replaced structure stays alive `KEEP_FRAMES` (4) frames, since SDL may still have frames in flight that trace it. When the world goes away (`VkRt.worldGone`), everything goes to that graveyard at once and an `epoch` stops a build in flight from publishing. When the pack asks for something else (`VkRt.pack`), each part hands over all it owns to `VkRtRetired`, which frees it as many frames later and after the running build. Waiting for the GPU is not enough: the frame being drawn already has the addresses in commands it has not submitted.

**Threads**: client thread unless a class says otherwise; the chunk builder only surveys lights, and each light grid (point and area) has its own worker thread.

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

In a normal instance, ray tracing needs `lwjgl-vulkan`, which lwjgl3ify does not install.
In a Prism or MultiMC instance (closed), add this at the top of `libraries` in `patches/org.lwjgl3.json`:

```json
{"downloads":{"artifact":{"sha1":"ffdaf1898192059f059d66f9fa37e3debcac10e0","size":8866042,"url":"https://repo1.maven.org/maven2/org/lwjgl/lwjgl-vulkan/3.4.3/lwjgl-vulkan-3.4.3.jar"}},"name":"org.lwjgl:lwjgl-vulkan:3.4.3"},
```

The version must match the instance's other LWJGL libraries. Updating lwjgl3ify in the instance removes the line, add it again.

Then:

1. Video settings > Renderer: SDL GPU (Vulkan driver). Restart.
2. Video settings > Ray Tracing Dev: enable Ray Tracing. Restart.
3. Load a shader pack that asks for ray tracing.

The page shows the GPU, what the pack asks for and what the engine holds. It can also reload the pack and rebuild the scene.
The log has one line from the self-test: `self-test PASS` means ray queries work on this GPU.

Settings are saved in `config/angelica-vkrt.properties`. A `-Dangelica.vkrt...=` JVM argument overrides the file.

## For shader packs

A small test pack is in `shaderpacks/AngelicaRT-test`: copy the folder into your `shaderpacks` and pick it. It has no look of its own, it shows what the fork gives:

| Menu | What it tests |
|---|---|
| Sun shadows | one ray per pixel on the TLAS, alpha test of leaves and plants |
| Reflections | closest hit and hit records, on water and polished blocks (`block.properties`) |
| Lamps | block light from the light grid (Traced, simple) or the area lights (Traced, precise), or the game's own |
| Debug | views for developers, see below |

Debug views: *Scene check* compares the TLAS with the depth buffer (green: same, red: something in front, blue: missing), *Textures* and *Block IDs* show the hit records, *Reflections* shows them alone, *No ray tracing* is there to compare.

Reflections are all traced, nothing comes from the screen: texture, tint and light levels are read from the hit records. Mobs, players and chests are in them, clouds are left out.

`lib/rt.glsl` and `lib/lights.glsl` are meant to be reused by other packs.

### Asking for it

In `shaders.properties`:

| Key | Gives |
|---|---|
| `angelica.rt=true` | the terrain TLAS and its hit records |
| `angelica.rt.entities=true` | entities in the TLAS |
| `angelica.rt.glass=true` | tinted glass in the TLAS |
| `angelica.rt.lights=true` | the block light grid |
| `angelica.rt.lights.area=true` | area lights (emissive faces) |
| `angelica.rt.lights.ids=...` | which block ids count as lights |

The player can turn entities and glass off on the Ray Tracing Dev page.

### Defines

`ANGELICA_RT` is defined when ray queries are up. Write a fallback for when it is not: other loaders, OpenGL, no RT GPU.
The others come with it and say what this build can give to a pack that asks:

| Define | What |
|---|---|
| `ANGELICA_RT_ENTITIES`, `ANGELICA_RT_GLASS` | entities, tinted glass |
| `ANGELICA_RT_ENTITY_TEXTURES` | the colour of entities: `angelica_rtEntityAtlas` and the looks in their records |
| `ANGELICA_RT_LIGHTS`, `ANGELICA_RT_LIGHT_IDS`, `ANGELICA_RT_LIGHT_AGGREGATES` | the light grid, `angelica.rt.lights.ids`, folded lights in it |
| `ANGELICA_RT_AREA_LIGHTS`, `ANGELICA_RT_AREA_AGGREGATES` | area lights, folded ones |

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

### Hit records

`angelica_rtRecords` points to a table of two `uint64` per instance custom index (bits above `0x3FFFFF` are flags, `0x400000` the tinted glass), one per geometry of the section: solid quads (opaque for the rays), then cutout quads (handed back as candidates); a section without solid quads has its cutout ones first. Each quad takes twelve words; a triangle's quad is `primitive >> 1`.

| Words | Content |
|---|---|
| 0-3 | atlas uv of the four corners, `u \| v << 16`, unorm16 |
| 4-7 | their vertex colours, RGBA8 |
| 8-9 | their light, `block \| sky << 8` (0..240 each), two corners per word |
| 10 | face normal, snorm8 x y z `\| flags << 24`: bit 0 mipmapped, bits 1-2 alpha cutoff (0, 0.01, 0.1, 0.5), bit 3 cutout pass, bits 4-7 light the block gives off |
| 11 | block id of `block.properties`, `0xFFFF` without one |

Entities (`angelica.rt.entities=true`): instance mask `0x04`, custom index `| 0x800000`, not opaque. Table slot `(index & 0x3FFFFF) * 2` holds the part of each triangle (one uint per primitive), slot + 1 two `vec4` per part (minimum corner with the margin in `w`, then maximum corner), TLAS space.
After the boxes come two `uvec4` per quad, its look. `w` of the first maximum corner is the number of parts, so the look of a triangle starts at vec4 `2 * (parts + (primitive >> 1))`:

| Words | Content |
|---|---|
| 0-3 | uv of the four corners in `angelica_rtEntityAtlas`, `u \| v << 16`, unorm16 |
| 4 | colour the part is drawn with, RGBA8 |
| 5 | `block \| sky << 8` light, `1 << 16` when it has a texture |
| 6 | face normal, snorm8 x y z |
| 7 | 0 |

The triangles are corners 0 1 2 and 0 2 3. The game's round shadows are off while a pack has entities. Only parts drawn by `ModelRenderer` are there: held and dropped items, and mods that draw their entities some other way, are not.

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

* Windows: the shim needs a Windows build. What to change is listed in the issue "Windows port of the shim".
* Testing on AMD or Intel GPUs: a log with the self-test line helps.
* Keep RT code behind the switch: with ray tracing off, nothing may change.
