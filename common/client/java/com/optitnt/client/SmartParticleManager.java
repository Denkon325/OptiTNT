package com.optitnt.client;

import com.optitnt.client.compat.ClientVersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.network.ExplosionEffectsPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;

/**
 * Client-side explosion particle manager with adaptive load limiting.
 * Tracks estimated active TNT particles, total engine particle count, client FPS,
 * and camera direction to throttle secondary smoke before core flashes when under load.
 */
public final class SmartParticleManager {
	private static final int LIFETIME_WINDOW_TICKS = 22;
	private static final int[] SPAWNED_HISTORY = new int[LIFETIME_WINDOW_TICKS];
	private static int historyCursor = 0;
	private static int estimatedActiveTntParticles = 0;
	private static int spawnedThisTick = 0;
	private static float smoothedBudgetScale = 1.0F;

	private SmartParticleManager() {
	}

	public static void tickClient() {
		// Advance rolling lifetime window
		historyCursor = (historyCursor + 1) % LIFETIME_WINDOW_TICKS;
		estimatedActiveTntParticles -= SPAWNED_HISTORY[historyCursor];
		if (estimatedActiveTntParticles < 0) {
			estimatedActiveTntParticles = 0;
		}
		SPAWNED_HISTORY[historyCursor] = 0;
		spawnedThisTick = 0;

		// Update adaptive scale smoothly every tick
		float targetScale = computeTargetBudgetScale();
		smoothedBudgetScale += (targetScale - smoothedBudgetScale) * 0.25F;
	}

	public static void clear() {
		java.util.Arrays.fill(SPAWNED_HISTORY, 0);
		historyCursor = 0;
		estimatedActiveTntParticles = 0;
		spawnedThisTick = 0;
		smoothedBudgetScale = 1.0F;
	}

	/**
	 * Handles a compact S2C batch of explosion cluster centers and spawns rich vanilla-like clouds.
	 */
	public static void handleExplosionEffects(ExplosionEffectsPayload payload) {
		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		if (level == null || payload.count() <= 0) {
			return;
		}

		OptiTntConfig cfg = OptiTntConfig.get();
		if (cfg.particleIntensity <= 0.001F || cfg.maxExplosionParticlesPerTick <= 0) {
			return;
		}

		float governorScale = cfg.smartParticleGovernor ? smoothedBudgetScale : 1.0F;
		int tickHardCap = Math.max(8, Math.round(cfg.maxExplosionParticlesPerTick * governorScale));
		int remainingBudget = tickHardCap - spawnedThisTick;
		if (remainingBudget <= 0) {
			return;
		}

		Vec3 camPos = ClientVersionCompat.getCameraPosition(mc);
		double camX = camPos.x;
		double camY = camPos.y;
		double camZ = camPos.z;

		int count = payload.count();
		float[] xs = payload.x();
		float[] ys = payload.y();
		float[] zs = payload.z();
		float[] powers = payload.power();
		short[] merged = payload.mergedCount();

		// Filter to clusters within 140 blocks and prioritize clusters in front of camera
		int[] selected = new int[count];
		int frontCount = 0;
		int backStart = count;
		double maxRangeSq = 140.0 * 140.0;

		for (int i = 0; i < count; i++) {
			double dx = xs[i] - camX;
			double dy = ys[i] - camY;
			double dz = zs[i] - camZ;
			double distSq = dx * dx + dy * dy + dz * dz;
			if (distSq > maxRangeSq) {
				continue;
			}
			// Clusters very close (< 14 blocks) always render; otherwise check camera view cone
			boolean inFront = distSq < 196.0 || ClientVersionCompat.dotCameraForward(mc, dx, dy, dz) > -0.25 * Math.sqrt(distSq);
			if (inFront) {
				selected[frontCount++] = i;
			} else if (distSq < 48.0 * 48.0) {
				selected[--backStart] = i;
			}
		}

		// Compact selected indices (in-front clusters first, nearby behind-camera clusters second)
		int totalVisible = frontCount;
		for (int i = backStart; i < count; i++) {
			selected[totalVisible++] = selected[i];
		}
		if (totalVisible == 0) {
			return;
		}

		RandomSource rand = level.getRandom();
		float intensity = cfg.particleIntensity * governorScale;

		// Distribute per-tick particle budget across visible clusters cleanly
		int perClusterBudget = Math.max(2, Math.min(36, remainingBudget / Math.max(1, totalVisible)));
		int clusterStride = 1;
		if (totalVisible * 3 > remainingBudget) {
			clusterStride = Math.max(1, (totalVisible * 3) / Math.max(1, remainingBudget));
		}

		for (int si = 0; si < totalVisible && remainingBudget > 0; si += clusterStride) {
			int idx = selected[si];
			double cx = xs[idx];
			double cy = ys[idx] + 0.5;
			double cz = zs[idx];
			float power = powers[idx];
			int mergedCount = merged[idx];

			double distSq = (cx - camX) * (cx - camX) + (cy - camY) * (cy - camY) + (cz - camZ) * (cz - camZ);
			float distScale = distSq > 64.0 * 64.0 ? 0.55F : 1.0F;
			float clusterIntensity = intensity * distScale * Math.min(2.2F, 1.0F + (float) Math.log1p(mergedCount - 1) * 0.45F);

			int used = 0;
			int clusterCap = Math.min(remainingBudget, Math.max(3, Math.round(perClusterBudget * distScale)));

			// 1. Core vanilla explosion flash (EXPLOSION_EMITTER scaled to super-cluster power + EXPLOSION puffs)
			if (mergedCount >= 2 || power >= 5.5F || (distSq < 64.0 * 64.0 && rand.nextFloat() < 0.65F)) {
				int emitters = power >= 9.0F ? 2 : 1;
				for (int em = 0; em < emitters; em++) {
					double ex = cx + (em == 0 ? 0.0 : (rand.nextDouble() - 0.5) * power * 0.7);
					double ey = cy + (em == 0 ? 0.0 : (rand.nextDouble() - 0.3) * power * 0.6);
					double ez = cz + (em == 0 ? 0.0 : (rand.nextDouble() - 0.5) * power * 0.7);
					level.addParticle(ParticleTypes.EXPLOSION_EMITTER, ex, ey, ez, 1.0, 0.0, 0.0);
					used += 2;
				}
			}

			int coreBursts = Mth.clamp(Math.round(2.5F * clusterIntensity), 1, Math.min(8, clusterCap - used));
			float spread = Math.min(7.5F, power * 0.55F);
			for (int b = 0; b < coreBursts && used < clusterCap; b++) {
				double ox = cx + (rand.nextDouble() - 0.5) * spread * 2.0;
				double oy = cy + (rand.nextDouble() - 0.4) * spread * 1.8;
				double oz = cz + (rand.nextDouble() - 0.5) * spread * 2.0;
				level.addParticle(ParticleTypes.EXPLOSION, ox, oy, oz, 0.0, 0.0, 0.0);
				used++;
			}

			// 2. Signature vanilla billowing POOF & SMOKE shockwave flying radially outward
			int smokeCount = Mth.clamp(Math.round(10.0F * clusterIntensity), 0, clusterCap - used);
			for (int s = 0; s < smokeCount && used < clusterCap; s++) {
				double rx = rand.nextDouble() * 2.0 - 1.0;
				double ry = rand.nextDouble() * 2.0 - 0.85; // slightly upward billowing plume
				double rz = rand.nextDouble() * 2.0 - 1.0;
				double len = Math.sqrt(rx * rx + ry * ry + rz * rz);
				if (len < 1.0E-4) continue;
				rx /= len;
				ry /= len;
				rz /= len;

				double rDist = (0.3 + rand.nextDouble() * 0.9) * Math.min(9.0, power * 0.6);
				double speed = (0.14 + rand.nextDouble() * 0.32) * Math.min(2.2, power * 0.25);

				// Mix of vanilla POOF (white shockwave puff) and SMOKE / LARGE_SMOKE
				float roll = rand.nextFloat();
				var particleType = roll < 0.58F
						? ParticleTypes.POOF
						: (roll < 0.85F ? ParticleTypes.SMOKE : ParticleTypes.LARGE_SMOKE);

				level.addParticle(
						particleType,
						cx + rx * rDist,
						cy + ry * rDist,
						cz + rz * rDist,
						rx * speed,
						ry * speed + 0.05,
						rz * speed
				);
				used++;
			}

			// 3. Hot sparks/embers on high-intensity bursts (first to drop under smart governor pressure)
			if (governorScale > 0.45F && used < clusterCap && (mergedCount >= 2 || rand.nextFloat() < 0.4F)) {
				int sparks = Math.min(3, clusterCap - used);
				for (int k = 0; k < sparks; k++) {
					double vx = (rand.nextDouble() - 0.5) * 0.45;
					double vy = rand.nextDouble() * 0.35 + 0.08;
					double vz = (rand.nextDouble() - 0.5) * 0.45;
					level.addParticle(ParticleTypes.FLAME, cx, cy, cz, vx, vy, vz);
					used++;
				}
			}

			recordSpawned(used);
			remainingBudget -= used;
		}
	}

	/**
	 * Emits subtle vanilla-like rising fuse smoke from visible fake TNTs, respecting the smart governor.
	 */
	public static void emitFuseSmoke(ClientLevel level, float[] x, float[] y, float[] z, int count) {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.fuseSmokeParticles || cfg.particleIntensity <= 0.001F || count <= 0) {
			return;
		}
		float governorScale = cfg.smartParticleGovernor ? smoothedBudgetScale : 1.0F;
		if (governorScale < 0.25F) {
			return;
		}

		int maxFuseSmoke = Math.max(1, Math.min(count, Math.round(32 * cfg.particleIntensity * governorScale)));
		int stride = Math.max(1, count / maxFuseSmoke);
		int offset = (int) (level.getGameTime() % stride);
		int spawned = 0;

		for (int i = offset; i < count && spawned < maxFuseSmoke; i += stride) {
			level.addParticle(ParticleTypes.SMOKE, x[i], y[i] + 1.05, z[i], 0.0, 0.02, 0.0);
			spawned++;
		}
		recordSpawned(spawned);
	}

	private static void recordSpawned(int n) {
		if (n <= 0) return;
		spawnedThisTick += n;
		SPAWNED_HISTORY[historyCursor] += n;
		estimatedActiveTntParticles += n;
	}

	private static float computeTargetBudgetScale() {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.smartParticleGovernor) {
			return 1.0F;
		}

		// Factor 1: Active OptiTNT particle pressure (smooth ramp down past 50% of limit)
		float limit = Math.max(200.0F, cfg.smartParticleActiveLimit);
		float ratio = estimatedActiveTntParticles / limit;
		float tntPressureScale;
		if (ratio <= 0.5F) {
			tntPressureScale = 1.0F;
		} else if (ratio >= 1.25F) {
			tntPressureScale = 0.12F;
		} else {
			float t = (ratio - 0.5F) / 0.75F;
			tntPressureScale = Mth.lerp(t, 1.0F, 0.12F);
		}

		// Factor 2: Global Minecraft ParticleEngine load
		float engineScale = 1.0F;
		Minecraft mc = Minecraft.getInstance();
		int totalEngineParticles = parseTotalParticles(mc.particleEngine.countParticles());
		if (totalEngineParticles > 3500) {
			float over = Math.min(1.0F, (totalEngineParticles - 3500) / 4500.0F);
			engineScale = Mth.lerp(over, 1.0F, 0.15F);
		}

		// Factor 3: Real-time client FPS protection
		float fpsScale = 1.0F;
		int fps = mc.getFps();
		int targetFps = cfg.smartParticleTargetFps;
		if (fps > 0 && fps < targetFps) {
			float fpsRatio = (float) fps / (float) targetFps;
			fpsScale = Math.max(0.10F, fpsRatio * fpsRatio);
		}

		return Math.clamp(Math.min(tntPressureScale, Math.min(engineScale, fpsScale)), 0.08F, 1.0F);
	}

	private static int parseTotalParticles(String raw) {
		if (raw == null || raw.isEmpty()) return 0;
		int val = 0;
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c >= '0' && c <= '9') {
				val = val * 10 + (c - '0');
			} else {
				break;
			}
		}
		return val;
	}

	public static int getEstimatedActiveTntParticles() {
		return estimatedActiveTntParticles;
	}

	public static float getSmoothedBudgetScale() {
		return smoothedBudgetScale;
	}
}
