// Names and explanations for players are in lang/
#define RT_STRENGTH 0.6 // Sun shadows: share of the light they take away [0.0 0.2 0.4 0.6 0.8 1.0]
#define RT_SIDES 1      // Daylight is weaker on the sides of blocks, lamps light them in full [0 1]
#define RT_CUTOUT 1     // Leaves and plants met by a shadow ray. 0: let it through, 1: alpha tested, 2: stop it [0 1 2]
#define RT_REFLECTIONS 2 // 0: none, 1: water, 2: water and polished blocks [0 1 2]
#define RT_LAMPS 2      // Block light. 0: the game's, 1: traced from the light grid, 2: traced from the area lights [0 1 2]
#define RT_LAMP_RAYS 4  // Area lights. Rays per pixel, to the strongest ones. 0: one to each [3 4 6 8 0]
#define RT_LAMP_SOFT 1  // Area lights. 0: rays to the centre, 1: spread over the lamp, mean of 8x8 pixels in deferred4 [0 1]
#define RT_LAMP_STORE 1 // Area lights, soft. 1: their light is kept on the surfaces and read from there, 0: traced for every pixel [0 1]
#define RT_LAMP_MIN 2   // Area lights. Light too weak to be worth a ray, in 1/2000 of white [0 1 2 4 8]
#define RT_BOUNCE 1     // Area lights. 1: their light comes back from walls, floors and ceilings [0 1]
#define RT_AREA_POWER 12 // Brightness of the area lights [1 2 4 6 8 12 16 24]

#define RT_SHINE 1 // Metal, polished stone: highlights of the lamps and what is around them [0 1]
#define RT_SHINE_SHARP 1 // Shiny blocks. 1: nearly mirrors, a ray for every pixel, 0: softer, a ray for one of four pixels [0 1]
#define RT_SHINE_LAMP 4 // How bright lamps are in shiny blocks, 1: like the lamp on the screen [2 3 4 6 9 14 19]
#define RT_WET 1 // Rain makes the ground shiny, with RT_SHINE [0 1]

// Debug. 0: off, 1: TLAS against the depth buffer, 2: albedo from the hit records, 3: block ids from the hit records, 4: nothing traced, 5: reflections alone
#define RT_VIEW 0 // [0 1 2 3 4 5]

#if defined ANGELICA_RT && (RT_VIEW == 0 || RT_VIEW == 5)
#define LIT_LATER // the deferred pass adds the block light
#if RT_LAMPS == 1 && defined ANGELICA_RT_LIGHTS || RT_LAMPS == 2 && defined ANGELICA_RT_AREA_LIGHTS
#define TRACED_LAMPS
#if RT_LAMPS == 2 && RT_LAMP_SOFT == 1
#define LAMPS_LATER // deferred4 adds them
#if RT_LAMP_STORE == 1 && defined ANGELICA_RT_STORED_LIGHT
#define STORED_LAMPS // deferred reads what is known, deferred1 traces the rest
#endif
#endif
#if RT_LAMPS == 2 && RT_BOUNCE == 1 && defined ANGELICA_RT_BOUNCE
#define TRACED_BOUNCE
#endif
#endif
#if RT_REFLECTIONS > 0
#define TRACED_REFLECTIONS
#endif
#if RT_SHINE == 1 && defined LAMPS_LATER
#define TRACED_SHINE // deferred2 traces it, deferred4 adds it
#if RT_SHINE_SHARP == 1
#define SHINE_FULL // colortex7 is as large as the screen (shaders.properties)
#endif
#endif
#endif
