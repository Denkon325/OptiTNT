package com.optitnt.compat;

import com.optitnt.OptiTntMod;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.level.lighting.LevelLightEngine;

import java.util.ArrayList;
import java.util.List;

/**
 * Runtime compatibility detector & coordinator for popular optimization and content mods.
 * Uses pure FabricLoader mod-ID checks (zero hard compile/runtime dependencies on any third-party mod).
 */
public final class ModCompat {
	private static final FabricLoader LOADER = FabricLoader.getInstance();

	public static final boolean LITHIUM = LOADER.isModLoaded("lithium");
	public static final boolean SODIUM = LOADER.isModLoaded("sodium");
	public static final boolean IRIS = LOADER.isModLoaded("iris");
	public static final boolean SCALABLELUX = LOADER.isModLoaded("scalablelux") || LOADER.isModLoaded("starlight");
	public static final boolean C2ME = LOADER.isModLoaded("c2me");
	public static final boolean FERRITECORE = LOADER.isModLoaded("ferritecore");
	public static final boolean IMMEDIATELYFAST = LOADER.isModLoaded("immediatelyfast");
	public static final boolean ENTITYCULLING = LOADER.isModLoaded("entityculling");
	public static final boolean MORECULLING = LOADER.isModLoaded("moreculling");
	public static final boolean KRYPTON = LOADER.isModLoaded("krypton");
	public static final boolean BADOPTIMIZATIONS = LOADER.isModLoaded("badoptimizations");
	public static final boolean SPARK = LOADER.isModLoaded("spark");
	public static final boolean MODMENU = LOADER.isModLoaded("modmenu");
	public static final boolean CARPET = LOADER.isModLoaded("carpet");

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
		if (SODIUM) detected.add("Sodium");
		if (IRIS) detected.add("Iris");
		if (LITHIUM) detected.add("Lithium (deferring Tier-0 single-explosion raycast)");
		if (SCALABLELUX) detected.add("ScalableLux/Starlight (native async lightChunk relight)");
		if (C2ME) detected.add("C2ME (locked PalettedContainer writes)");
		if (FERRITECORE) detected.add("FerriteCore");
		if (IMMEDIATELYFAST) detected.add("ImmediatelyFast");
		if (ENTITYCULLING) detected.add("EntityCulling");
		if (MORECULLING) detected.add("MoreCulling");
		if (KRYPTON) detected.add("Krypton");
		if (BADOPTIMIZATIONS) detected.add("BadOptimizations");
		if (SPARK) detected.add("Spark");
		if (MODMENU) detected.add("ModMenu");
		if (CARPET) detected.add("Carpet");

		if (!detected.isEmpty()) {
			OptiTntMod.LOGGER.info("OptiTNT companion mod compatibility active for: {}", String.join(", ", detected));
		}
	}
}
