// Names and explanations for players are in lang/
#define RT_STRENGTH 0.6 // Sun shadows: share of the light they take away [0.0 0.2 0.4 0.6 0.8 1.0]
#define RT_CUTOUT 1     // Leaves and plants met by a shadow ray. 0: let it through, 1: alpha tested, 2: stop it [0 1 2]
#define RT_REFLECTIONS 2 // 0: none, 1: water, 2: water and polished blocks [0 1 2]
#define RT_LAMPS 1      // Block light. 0: the game's, 1: traced from the light grid, 2: traced from the area lights [0 1 2]
#define RT_LAMP_SOFT 0  // Area lights. 0: a ray to the centre, 1: to a random point, soft but noisy [0 1]
#define RT_FOLD_RAYS 1  // Area lights. Rays to each group of faces a full cell folded together [1 2 4]
#define RT_LAMP_MIN 2   // Area lights. Light too weak to be worth a ray, in 1/2000 of white [0 1 2 4 8]
#define RT_AREA_POWER 12 // Brightness of the area lights [1 2 4 6 8 12 16 24]

// Debug. 0: off, 1: TLAS against the depth buffer, 2: albedo from the hit records, 3: block ids from the hit records, 4: nothing traced, 5: reflections alone
#define RT_VIEW 0 // [0 1 2 3 4 5]

#if defined ANGELICA_RT && (RT_VIEW == 0 || RT_VIEW == 5)
#define LIT_LATER // the deferred pass adds the block light
#if RT_LAMPS == 1 && defined ANGELICA_RT_LIGHTS || RT_LAMPS == 2 && defined ANGELICA_RT_AREA_LIGHTS
#define TRACED_LAMPS
#endif
#if RT_REFLECTIONS > 0
#define TRACED_REFLECTIONS
#endif
#endif
