package com.optitnt.config;

/**
 * Built-in configuration presets selectable in the main config screen.
 */
public enum OptiTntPreset {
	BALANCED("balanced"),
	PERFORMANCE("performance"),
	CINEMATIC("cinematic"),
	VANILLA_PLUS("vanilla_plus");

	private final String id;

	OptiTntPreset(String id) {
		this.id = id;
	}

	public String getId() {
		return id;
	}

	public void applyTo(OptiTntConfig cfg) {
		cfg.enabled = true;
		cfg.optimizeVanillaExplosions = true;

		switch (this) {
			case BALANCED -> {
				cfg.simulationMode = "ACCURATE";
				cfg.radarEnabled = true;
				cfg.radarRadius = 10;
				cfg.radarThreshold = 20;
				cfg.entityThreshold = 48;
				cfg.maxVirtualTnt = 250_000;
				cfg.maxExplosionBudgetMs = 8.0;
				cfg.maxSectionSyncsPerTick = 36;
				cfg.maxVisualTntCount = 600;
				cfg.visualSyncIntervalTicks = 2;
				cfg.dedupClusterSize = 0.75;
				cfg.massDropMode = "LIMITED";
				cfg.massDropChance = 0.05f;
				cfg.maxDropsPerSecond = 48;
				cfg.maxSoundsPerTick = 4;
				cfg.particleIntensity = 1.25f;
				cfg.maxExplosionParticlesPerTick = 420;
				cfg.smartParticleGovernor = true;
				cfg.smartParticleActiveLimit = 1800;
				cfg.smartParticleTargetFps = 50;
				cfg.fuseSmokeParticles = true;
				cfg.borderUpdateBudgetPerTick = 256;
				cfg.lightUpdateBudgetPerTick = 512;
			}
			case PERFORMANCE -> {
				cfg.simulationMode = "FAST";
				cfg.radarEnabled = true;
				cfg.radarRadius = 12;
				cfg.radarThreshold = 8;
				cfg.entityThreshold = 16;
				cfg.maxVirtualTnt = 250_000;
				cfg.maxExplosionBudgetMs = 6.0;
				cfg.maxSectionSyncsPerTick = 20;
				cfg.maxVisualTntCount = 250;
				cfg.visualSyncIntervalTicks = 3;
				cfg.dedupClusterSize = 1.25;
				cfg.massDropMode = "NONE";
				cfg.massDropChance = 0.0f;
				cfg.maxDropsPerSecond = 0;
				cfg.maxSoundsPerTick = 2;
				cfg.particleIntensity = 0.65f;
				cfg.maxExplosionParticlesPerTick = 180;
				cfg.smartParticleGovernor = true;
				cfg.smartParticleActiveLimit = 900;
				cfg.smartParticleTargetFps = 60;
				cfg.fuseSmokeParticles = false;
				cfg.borderUpdateBudgetPerTick = 128;
				cfg.lightUpdateBudgetPerTick = 256;
			}
			case CINEMATIC -> {
				cfg.simulationMode = "ACCURATE";
				cfg.radarEnabled = true;
				cfg.radarRadius = 10;
				cfg.radarThreshold = 16;
				cfg.entityThreshold = 48;
				cfg.maxVirtualTnt = 250_000;
				cfg.maxExplosionBudgetMs = 14.0;
				cfg.maxSectionSyncsPerTick = 64;
				cfg.maxVisualTntCount = 1200;
				cfg.visualSyncIntervalTicks = 1;
				cfg.dedupClusterSize = 0.55;
				cfg.massDropMode = "LIMITED";
				cfg.massDropChance = 0.08f;
				cfg.maxDropsPerSecond = 64;
				cfg.maxSoundsPerTick = 6;
				cfg.particleIntensity = 1.85f;
				cfg.maxExplosionParticlesPerTick = 850;
				cfg.smartParticleGovernor = true;
				cfg.smartParticleActiveLimit = 3200;
				cfg.smartParticleTargetFps = 40;
				cfg.fuseSmokeParticles = true;
				cfg.borderUpdateBudgetPerTick = 384;
				cfg.lightUpdateBudgetPerTick = 768;
			}
			case VANILLA_PLUS -> {
				cfg.simulationMode = "ACCURATE";
				cfg.radarEnabled = false;
				cfg.radarRadius = 8;
				cfg.radarThreshold = 64;
				cfg.entityThreshold = 256;
				cfg.maxVirtualTnt = 100_000;
				cfg.maxExplosionBudgetMs = 10.0;
				cfg.maxSectionSyncsPerTick = 48;
				cfg.maxVisualTntCount = 800;
				cfg.visualSyncIntervalTicks = 1;
				cfg.dedupClusterSize = 0.5;
				cfg.massDropMode = "LIMITED";
				cfg.massDropChance = 0.15f;
				cfg.maxDropsPerSecond = 96;
				cfg.maxSoundsPerTick = 6;
				cfg.particleIntensity = 1.25f;
				cfg.maxExplosionParticlesPerTick = 500;
				cfg.smartParticleGovernor = true;
				cfg.smartParticleActiveLimit = 2000;
				cfg.smartParticleTargetFps = 45;
				cfg.fuseSmokeParticles = true;
				cfg.borderUpdateBudgetPerTick = 512;
				cfg.lightUpdateBudgetPerTick = 1024;
			}
		}
		cfg.clamp();
	}

	/**
	 * Detects whether cfg currently matches one of the built-in presets, or returns null (Custom).
	 */
	public static OptiTntPreset detect(OptiTntConfig cfg) {
		for (OptiTntPreset preset : values()) {
			OptiTntConfig ref = new OptiTntConfig();
			preset.applyTo(ref);
			if (matches(cfg, ref)) {
				return preset;
			}
		}
		return null;
	}

	private static boolean matches(OptiTntConfig a, OptiTntConfig b) {
		return a.enabled == b.enabled
				&& a.simulationMode.equals(b.simulationMode)
				&& a.optimizeVanillaExplosions == b.optimizeVanillaExplosions
				&& a.radarEnabled == b.radarEnabled
				&& a.radarRadius == b.radarRadius
				&& a.radarThreshold == b.radarThreshold
				&& a.entityThreshold == b.entityThreshold
				&& a.maxVirtualTnt == b.maxVirtualTnt
				&& Math.abs(a.maxExplosionBudgetMs - b.maxExplosionBudgetMs) < 0.05
				&& a.maxSectionSyncsPerTick == b.maxSectionSyncsPerTick
				&& a.maxVisualTntCount == b.maxVisualTntCount
				&& a.visualSyncIntervalTicks == b.visualSyncIntervalTicks
				&& Math.abs(a.dedupClusterSize - b.dedupClusterSize) < 0.02
				&& a.massDropMode.equals(b.massDropMode)
				&& a.maxDropsPerSecond == b.maxDropsPerSecond
				&& Math.abs(a.massDropChance - b.massDropChance) < 0.005f
				&& a.maxSoundsPerTick == b.maxSoundsPerTick
				&& Math.abs(a.particleIntensity - b.particleIntensity) < 0.02f
				&& a.maxExplosionParticlesPerTick == b.maxExplosionParticlesPerTick
				&& a.smartParticleGovernor == b.smartParticleGovernor
				&& a.smartParticleActiveLimit == b.smartParticleActiveLimit
				&& a.smartParticleTargetFps == b.smartParticleTargetFps
				&& a.fuseSmokeParticles == b.fuseSmokeParticles
				&& a.borderUpdateBudgetPerTick == b.borderUpdateBudgetPerTick
				&& a.lightUpdateBudgetPerTick == b.lightUpdateBudgetPerTick;
	}
}
