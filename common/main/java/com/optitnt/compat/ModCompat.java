package com.optitnt.compat;

import com.optitnt.OptiTntMod;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.level.lighting.LevelLightEngine;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime compatibility detector & coordinator for companion mods.
 */
public final class ModCompat {
	private static final FabricLoader LOADER = FabricLoader.getInstance();
	private static final boolean SCALABLELUX = LOADER.isModLoaded("scalablelux") || LOADER.isModLoaded("starlight");

	private static final String[][] COMPANION_MODS = {
			{"sodium", "Sodium"},
			{"iris", "Iris"},
			{"lithium", "Lithium (deferring Tier-0 single-explosion raycast)"},
			{"ferritecore", "FerriteCore"},
			{"immediatelyfast", "ImmediatelyFast"},
			{"entityculling", "EntityCulling"},
			{"moreculling", "MoreCulling"},
			{"krypton", "Krypton"},
			{"badoptimizations", "BadOptimizations"},
			{"spark", "Spark"},
			{"modmenu", "ModMenu"},
			{"carpet", "Carpet"}
	};

	private ModCompat() {
	}

	/**
	 * Returns true if the active light engine is Starlight / ScalableLux (where vanilla
	 * setLightEnabled / propagateLightSources are no-ops and ThreadedLevelLightEngine.lightChunk(chunk, false)
	 * is the native full-chunk relight path).
	 */
	public static boolean isStarlightLightEngine(LevelLightEngine lightEngine) {
		if (SCALABLELUX) {
			return true;
		}
		if (lightEngine == null) {
			return false;
		}
		String className = lightEngine.getClass().getName();
		return className.contains("starlight") || className.contains("scalablelux");
	}

	/**
	 * Logs detected companion mods and active compatibility adaptations at mod startup.
	 */
	public static void logDetectedMods() {
		List<String> detected = new ArrayList<>();
		if (SCALABLELUX) {
			detected.add("ScalableLux/Starlight (native async lightChunk relight)");
		}
		for (String[] entry : COMPANION_MODS) {
			if (LOADER.isModLoaded(entry[0])) {
				detected.add(entry[1]);
			}
		}
		if (!detected.isEmpty()) {
			OptiTntMod.LOGGER.info("OptiTNT companion mod compatibility active for: {}", String.join(", ", detected));
		}
	}
}
