package com.optitnt.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.optitnt.OptiTntMod;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;

public class OptiTntConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("optitnt.json");

	private static OptiTntConfig instance = new OptiTntConfig();

	/** Master enable switch for OptiTNT */
	public boolean enabled = true;

	/** Calculation mode: "ACCURATE", "ACCURATE_WAVEFRONT", or "FAST". */
	public String simulationMode = "ACCURATE";

	/** Cache block lookups during regular vanilla explosions. */
	public boolean optimizeVanillaExplosions = true;

	/** Pre-Scan Radar: scan around newly ignited TNT to detect large deposits before first detonation */
	public boolean radarEnabled = true;

	/** Radar scan radius in blocks around an ignited TNT */
	public int radarRadius = 10;

	/** Number of TNT blocks within radarRadius to immediately arm OptiTNT mass mode */
	public int radarThreshold = 20;

	/** Number of active vanilla PrimedTnt entities in a level before auto-switching to virtual TNT */
	public int entityThreshold = 48;

	/** Keep redstone-triggered / dispenser / water TNT contraptions (cannons, player launchers) in pure Tier-0 Optimized Vanilla */
	public boolean preserveRedstoneContraptions = true;

	/** Max simultaneous TNT blocks/entities in a redstone/water contraption kept in pure Optimized Vanilla before switching to mass mode */
	public int redstoneContraptionLimit = 256;

	/** Maximum virtual TNT allowed simultaneously per level (safety cap against OOM) */
	public int maxVirtualTnt = 250_000;

	/** Per-tick CPU budget (ms) for solving mass explosions and writing chunks */
	public double maxExplosionBudgetMs = 8.0;

	/** Maximum chunk sections synced to clients per tick (prevents client mesh-rebuild slideshow) */
	public int maxSectionSyncsPerTick = 36;

	/** Maximum fake TNT cubes rendered simultaneously on the client */
	public int maxVisualTntCount = 600;

	/** How often (in ticks) server syncs fake TNT visual proxies when > 64 virtual TNTs are active */
	public int visualSyncIntervalTicks = 2;

	/** Distance in blocks within which virtual TNTs are synced for fake visual rendering */
	public double visualSyncRange = 128.0;

	/** Spatial cluster merge grid size (blocks) for TNTs detonating in the same tick */
	public double dedupClusterSize = 0.75;

	/** Drop behavior during mass detonations: "NONE", "LIMITED", or "REDUCED" */
	public String massDropMode = "LIMITED";

	/** Max ItemEntities spawned per second in LIMITED/REDUCED drop mode */
	public int maxDropsPerSecond = 48;

	/** Chance (0.0 - 1.0) for a destroyed block to contribute to aggregated drops in REDUCED/LIMITED mode */
	public float massDropChance = 0.05f;

	/** Max explosion sounds broadcast per tick during mass detonations */
	public int maxSoundsPerTick = 4;

	/** Overall client-side explosion particle intensity multiplier (0.0 - 3.0, default 1.25 = rich vanilla look) */
	public float particleIntensity = 1.25f;

	/** Max explosion particles spawned on the client per tick */
	public int maxExplosionParticlesPerTick = 420;

	/** Smart adaptive particle governor: dynamically throttles smoke/debris under high particle load or low FPS */
	public boolean smartParticleGovernor = true;

	/** Max estimated concurrent active OptiTNT particles before the smart governor smoothly scales down */
	public int smartParticleActiveLimit = 1800;

	/** Target minimum FPS for the smart particle governor (below this, secondary smoke scales down smoothly) */
	public int smartParticleTargetFps = 50;

	/** Emit vanilla-style rising fuse smoke particles from visible fake TNTs */
	public boolean fuseSmokeParticles = true;

	/** Max crater-border neighbor/fluid/falling-block updates processed per tick */
	public int borderUpdateBudgetPerTick = 256;

	/** Max light block checks processed per tick from crater borders */
	public int lightUpdateBudgetPerTick = 512;

	public static OptiTntConfig get() {
		return instance;
	}

	public static OptiTntConfig createDefaults() {
		return new OptiTntConfig();
	}

	public OptiTntConfig copy() {
		OptiTntConfig c = new OptiTntConfig();
		c.enabled = this.enabled;
		c.simulationMode = this.simulationMode;
		c.optimizeVanillaExplosions = this.optimizeVanillaExplosions;
		c.radarEnabled = this.radarEnabled;
		c.radarRadius = this.radarRadius;
		c.radarThreshold = this.radarThreshold;
		c.entityThreshold = this.entityThreshold;
		c.preserveRedstoneContraptions = this.preserveRedstoneContraptions;
		c.redstoneContraptionLimit = this.redstoneContraptionLimit;
		c.maxVirtualTnt = this.maxVirtualTnt;
		c.maxExplosionBudgetMs = this.maxExplosionBudgetMs;
		c.maxSectionSyncsPerTick = this.maxSectionSyncsPerTick;
		c.maxVisualTntCount = this.maxVisualTntCount;
		c.visualSyncIntervalTicks = this.visualSyncIntervalTicks;
		c.visualSyncRange = this.visualSyncRange;
		c.dedupClusterSize = this.dedupClusterSize;
		c.massDropMode = this.massDropMode;
		c.maxDropsPerSecond = this.maxDropsPerSecond;
		c.massDropChance = this.massDropChance;
		c.maxSoundsPerTick = this.maxSoundsPerTick;
		c.particleIntensity = this.particleIntensity;
		c.maxExplosionParticlesPerTick = this.maxExplosionParticlesPerTick;
		c.smartParticleGovernor = this.smartParticleGovernor;
		c.smartParticleActiveLimit = this.smartParticleActiveLimit;
		c.smartParticleTargetFps = this.smartParticleTargetFps;
		c.fuseSmokeParticles = this.fuseSmokeParticles;
		c.borderUpdateBudgetPerTick = this.borderUpdateBudgetPerTick;
		c.lightUpdateBudgetPerTick = this.lightUpdateBudgetPerTick;
		return c;
	}

	public static void setAndSave(OptiTntConfig newConfig) {
		newConfig.clamp();
		instance = newConfig;
		save();
	}

	public static void load() {
		if (Files.exists(CONFIG_PATH)) {
			try (Reader reader = Files.newBufferedReader(CONFIG_PATH)) {
				OptiTntConfig loaded = GSON.fromJson(reader, OptiTntConfig.class);
				if (loaded != null) {
					loaded.clamp();
					instance = loaded;
					save(); // Persist any newly added default fields on version upgrades
				}
			} catch (Exception e) {
				OptiTntMod.LOGGER.error("Failed to load optitnt.json, using defaults", e);
				instance = new OptiTntConfig();
			}
		} else {
			instance = new OptiTntConfig();
			save();
		}
	}

	public static void save() {
		try {
			Files.createDirectories(CONFIG_PATH.getParent());
			try (Writer writer = Files.newBufferedWriter(CONFIG_PATH)) {
				GSON.toJson(instance, writer);
			}
		} catch (IOException e) {
			OptiTntMod.LOGGER.error("Failed to save optitnt.json", e);
		}
	}

	public void clamp() {
		if (simulationMode == null
				|| (!simulationMode.equals("ACCURATE")
				&& !simulationMode.equals("ACCURATE_WAVEFRONT")
				&& !simulationMode.equals("FAST"))) {
			simulationMode = "ACCURATE";
		}
		radarRadius = Math.clamp(radarRadius, 2, 24);
		radarThreshold = Math.clamp(radarThreshold, 2, 512);
		entityThreshold = Math.clamp(entityThreshold, 4, 2048);
		redstoneContraptionLimit = Math.clamp(redstoneContraptionLimit, 32, 1024);
		maxVirtualTnt = Math.clamp(maxVirtualTnt, 1000, 1_000_000);
		maxExplosionBudgetMs = Math.clamp(maxExplosionBudgetMs, 1.0, 45.0);
		maxSectionSyncsPerTick = Math.clamp(maxSectionSyncsPerTick, 4, 256);
		maxVisualTntCount = Math.clamp(maxVisualTntCount, 0, 2000);
		visualSyncIntervalTicks = Math.clamp(visualSyncIntervalTicks, 1, 10);
		visualSyncRange = Math.clamp(visualSyncRange, 32.0, 256.0);
		dedupClusterSize = Math.clamp(dedupClusterSize, 0.25, 3.0);
		if (massDropMode == null || (!massDropMode.equals("NONE") && !massDropMode.equals("LIMITED") && !massDropMode.equals("REDUCED"))) {
			massDropMode = "LIMITED";
		}
		maxDropsPerSecond = Math.clamp(maxDropsPerSecond, 0, 512);
		massDropChance = Math.clamp(massDropChance, 0.0f, 1.0f);
		maxSoundsPerTick = Math.clamp(maxSoundsPerTick, 0, 16);
		particleIntensity = Math.clamp(particleIntensity, 0.0f, 3.0f);
		maxExplosionParticlesPerTick = Math.clamp(maxExplosionParticlesPerTick, 0, 1500);
		smartParticleActiveLimit = Math.clamp(smartParticleActiveLimit, 200, 5000);
		smartParticleTargetFps = Math.clamp(smartParticleTargetFps, 15, 144);
		borderUpdateBudgetPerTick = Math.clamp(borderUpdateBudgetPerTick, 0, 4096);
		lightUpdateBudgetPerTick = Math.clamp(lightUpdateBudgetPerTick, 0, 4096);
	}
}
