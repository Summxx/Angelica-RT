<h1 align="center">Angelica RT</h1>

<p align="center">
  <b>Angelica with hardware ray tracing for shader packs.</b>
</p>

<p align="center">
  <sup><b><a href="https://github.com/GTNewHorizons/Angelica">Angelica</a> · <a href="docs/ray-tracing.md">Docs</a> · <a href="https://discord.gg/ZgXeQqePy3">Discord</a> · <a href="LICENSE">License</a></b></sup>
</p>

This is a fork of [Angelica](https://github.com/GTNewHorizons/Angelica) for GTNH (Minecraft 1.7.10). It turns on the ray tracing cores of your graphics card and lets a shader pack use them: the pack gets the world as triangles on the GPU and traces its own rays.

> **It's for developers.** There is no release yet, only the builds of each commit. On its own it changes nothing in the picture: you need a pack that traces rays, and for now that's the small test pack in this repo.

Found a bug? Open an issue here or come on [Discord](https://discord.gg/ZgXeQqePy3). Please don't report it to the Angelica team.

---

## What's in it

* The terrain around you on the GPU, updated when you build or break
* Mobs, players, chests and stained glass too, if the pack asks for them. Entities come with their textures and armour
* A list of the lamps around you with their colour, microblocks included
* Glowing faces as area lights, read from the resource pack's emission maps
* A **Ray Tracing Dev** page in the video settings: status, numbers, pack reload
* A test pack with sun shadows, reflections (mobs and players included) and lamp light, to see that it works and copy from

With ray tracing off, or on OpenGL, it's plain Angelica.

---

## Try it

1. Take the jar and the `AngelicaRT-test` zip from the last run under [Actions](https://github.com/Summxx/Angelica-RT/actions?query=branch%3Art) (you have to be logged in to GitHub). The jar is `angelica-<version>.jar`, without anything after the version. Put it in `mods/` in place of Angelica.
   Or build it with `./gradlew assemble` (JDK 25 and a C compiler, on Windows [MinGW-w64](https://www.mingw-w64.org/) `gcc`) and take `build/libs/angelica-<version>.jar`.
2. In the video settings, set the **Renderer** to SDL GPU and turn on **Ray Tracing** in Ray Tracing Dev. Restart.
3. Put the `AngelicaRT-test` zip (or the folder from `shaderpacks/`) into your `shaderpacks/` and pick it. Update it together with the jar.

Look at the shadows of the trees, the edge of a lake, or a torch at night. Every setting of the pack says what it does when you hover it.

---

## Where it works

| | |
| --- | --- |
| Linux, NVIDIA RTX | works, tested on a laptop RTX 3060 |
| Linux, AMD RX | works, tested on an RX 7900 XTX and an RX 9070 XT |
| Linux, Intel | should work with `VK_KHR_ray_query`, not tested yet |
| Windows, NVIDIA RTX | works, tested on an RTX 3090 |
| Windows, AMD RX | works, tested on an RX 7900 XTX and an RX 7700 XT |
| Windows, Intel | should work with `VK_KHR_ray_query`, not tested yet |
| macOS | no |

If you have an Intel card, tell us what the `self-test` line of your log says, even when it works.

---

## Making a pack

One line in `shaders.properties` is enough to start:

```properties
angelica.rt=true
```

Uniforms, buffers and examples are in [docs/ray-tracing.md](docs/ray-tracing.md). `lib/rt.glsl` and `lib/lights.glsl` of the test pack are made to be reused.

---

## Known issues

* The SDL GPU renderer is still experimental in Angelica, some shader packs don't load on it.
* Entities in rays are one frame late.
* In first person your own reflection has no armour yet, only the skin.
* Held and dropped items are not in the rays yet, and neither are mobs from mods that don't use the vanilla model classes.

---

## AI use

AI tools are fine here, as long as you can stand behind what you send:

* **You can explain it.** If you can't say what your change does and how it fits with the rest without the help of an AI, don't send it.
* **You went over it yourself.** Read it, test it in game, fix what's wrong, and cut what isn't needed before opening a PR. The tool doesn't check its own work, you do.
* **Your words.** Issues, PR descriptions and commit messages should say what you mean, in your own voice. Translating them with AI is fine.

Small note from me: English isn't my first language, I use AI to translate my docs and messages.

Anything meant to go upstream into [Angelica](https://github.com/GTNewHorizons/Angelica) has to follow their [AI policy](AI_POLICY.md), which is stricter (no AI co-authored commits, among other things).

---

## What's next

First goal: make it work everywhere, on Windows and Linux, with AMD and NVIDIA cards. Here is what's left before an alpha release.

**Windows port** ([#1](https://github.com/Summxx/Angelica-RT/issues/1))

- [x] The shim builds as a DLL and the game loads it
- [x] The log says `self-test PASS`
- [x] The test pack shows its shadows, reflections and lamp light
- [x] It survives a pack reload, a window resize and a change of dimension
- [x] The same jar works on Windows and Linux

**Cards**

- [x] NVIDIA on Linux
- [x] NVIDIA on Windows
- [x] AMD on Linux
- [x] AMD on Windows
- [ ] Intel, a bonus: it won't hold the alpha back

**Alpha**

- [ ] FPS of the test pack on a few cards
- [ ] A jar to download

A shader that uses this fork has been in the works for a few weeks already: **ChromaRT**. It gives us a real base to see what's missing in game and develop it here.

Want to help us get there? Tests on Windows and on other AMD cards are what we need most.

**Planned by contributors**

Working on a feature, or planning one? Add it here with your name in a PR, so everyone knows what's coming.

---

## Credits

The ray tracing part is by OBS07. Everything else is Angelica and the people below.

* ShadersMod
  * Original ShadersMods: karyonix, sonic ether, id_miner, daxnitro
  * eigenraven, Caedis, glowredman, and mitchej123 for the conversion of ASM to Mixin
  * eigenraven and vlaetansky for getting the original ShadersMod compiling again
* ArchaicFix
  * Includes graphic enhancements from [ArchaicFix](https://github.com/embeddedt/ArchaicFix/tree/4afb943751883b27a1f0aa7c5ba71698bc897e95) by embeddedt under the [LGPL](https://github.com/embeddedt/ArchaicFix/blob/main/LICENSE.md)
* NotFine
  * Includes modified version of [NotFine](https://github.com/jss2a98aj/NotFine/tree/a2652e24b5654f437fb7138f6d1f5e947a7d7125) by jss2a98aj under the LGPL
* Iris Shaders
  * The [Iris](https://github.com/IrisShaders/Iris) Team: coderbot, IMS212, Justsnoopy30, FoundationGames
  * Asek3 for the Iris Forge port [Oculus](https://github.com/Asek3/Oculus/tree/839ce8eca8cf0c4f6b7a1322b906e5c99125ca69)
  * Backported code under the LGPL
* Sodium / Celeritas
  * JellySquid & the CaffeineMC team, for making Sodium in the first place
  * Embeddedt for Celeritas used under the LGPL 3.0
* Reese's Sodium Options
  * FlashyReese for [Reese's Sodium Options](https://github.com/FlashyReese/reeses-sodium-options/tree/aa4ea67047cf53e54976e93c6bb1ab5ba16b142b) under the [MIT license](https://github.com/FlashyReese/reeses-sodium-options/blob/aa4ea67047cf53e54976e93c6bb1ab5ba16b142b/LICENSE.txt)
* Neodymium
  * Makamys for [Neodymium](https://github.com/makamys/Neodymium) - Various Tessellator -> Quad functionality taken under the LGPL 3
* MCPatcherForge
  * Original [MCPatcher](https://bitbucket.org/prupe/mcpatcher/src/master/): Paul Rupe
  * [Forge version](https://github.com/mist475/MCPatcherForge): Mist475 under LGPL 3.0 with default ctm textures for glass and bookshelves by DarkBum under CC-BY-SA
* HUDCaching
  * Created by [Moulberry](https://github.com/Moulberry/MCHUDCaching), backported from [Patcher](https://github.com/Sk1erLLC/Patcher) mod by Alexdoru under the CC-BY-SA-NC 4.0 license
* Angelica
  * mitchej123, Omni, Makamys, Embeddedt, NanoLive, Caedis, Cardinalstar, Alexdoru, Eigenraven, mist475, Clepto, kurrycat for helping get Angelica up and running!
  * IMS, jss2a98aj, || dbp ||, roadhog360 for advice and moral support
* Forge 1.12+
  * Some files have been taken from Minecraft Forge under the LGPL 2.1 license and are marked as such
* FRAPI and Indigo
  * Model building API heavily inspired by/copied from Fabric's; upstream may use it under the original Apache 2.0
    license, see LICENSE in `com.gtnewhorizons.angelica.models`
* Dynamic Lights
  * LambdAurora for [LambDynamicLights](https://github.com/LambdAurora/LambDynamicLights) under the MIT license, and the Forge port anthxnymc for [DynamicLightsReforged](https://github.com/anthxnymc/DynamicLightsReforged), also under the MIT license
* Embeddedt and Ferri_Arnus for [glsl-transformation-lib](https://github.com/TauMC/glsl-transformation-lib)
  * Also for work on [Monocle](https://github.com/ferriarnus/Monocle) which was used as a reference for implementing glsl-transformation-lib
  * Code from both glsl-transformation-lib and Monocle taken under their respective LGPL 3.0 licenses
* FalseTweaks
  * FalsePattern for [FalseTweaks](https://github.com/falsepattern/falsetweaks) - Item Rendering Optimizations taken from FalseTweaks under the LGPL 3.0 license
* Beddium
  * Ven and Falsepattern for [Beddium](https://github.com/vfx-dev/Beddium) - MinimapRenderer, SafeChunkTracker, and some debug commands adapted under the LGPL 3.0 License
* [Mesa](https://gitlab.freedesktop.org/mesa/mesa) - Code ported and/or inspired from Mesa - under the MIT license
  * Display list ID allocator ported from [util_idalloc](https://gitlab.freedesktop.org/mesa/mesa/-/blob/main/src/util/u_idalloc.c) (Copyright 2017 Valve Corporation)
  * FFP vertex shader generation inspired by ffvertex_prog.c (Copyright 2007 VMware, Inc.)
  * FFP fragment shader generation inspired by ff_fragment_shader.c (Copyright 2007, 2009 VMware, Inc. / 2010-2011 Intel Corporation)
  * Fog parameter optimization inspired by st_nir_lower_fog.c (Copyright 2023 Google LLC) and prog_statevars.c (Copyright 1999-2007 Brian Paul)
* Blur
  * tterrag for [Blur](https://github.com/tterrag1098/Blur) - Menu blur based on Blur under the MIT license
* RGSS Terrain Texture Filtering
  * Indiesoft for [defold-sharp-sprite](https://github.com/indiesoftby/defold-sharp-sprite), used as the reference implementation under the MIT license
