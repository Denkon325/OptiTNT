package com.optitnt.explosion;

import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.network.ExplosionEffectsPayload;
import com.optitnt.tnt.VirtualTntManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.SectionPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * Mass Explosion Solver:
 * Batches all virtual TNTs detonating in a tick into spatially deduplicated clusters,
 * solves block destruction via adaptive-LOD section-cached raycasting directly into
 * 4096-bit chunk-section bitmasks (zero BlockPos allocations), applies outward chain-reaction
 * impulse to nearby virtual TNTs (via Spatial Hash Grid) and real entities, and delegates
 * direct chunk writing to DirectChunkApplicator.
 */
public final class MassExplosionEngine {
	private static final RayTable RAYS_HIGH = buildRayTable(16);   // 1352 rays (exact vanilla)
	private static final RayTable RAYS_MEDIUM = buildRayTable(12); // 728 rays
	private static final RayTable RAYS_LOW = buildRayTable(10);    // 488 rays

	private final ServerLevel level;
	private final DirectChunkApplicator applicator;
	private final VersionCompat.ExplosionHandle batchExplosion;

	// Reusable per-tick collections to minimize GC allocations
	private final Long2ObjectOpenHashMap<BlastCluster> clusterGrid = new Long2ObjectOpenHashMap<>(256);
	private final List<BlastCluster> activeClusters = new ArrayList<>(256);
	private final Long2ObjectOpenHashMap<long[]> sectionMasks = new Long2ObjectOpenHashMap<>(128);
	private final Long2ObjectOpenHashMap<LevelChunk> chunkCache = new Long2ObjectOpenHashMap<>(64);

	public MassExplosionEngine(ServerLevel level, DirectChunkApplicator applicator) {
		this.level = level;
		this.applicator = applicator;
		this.batchExplosion = VersionCompat.createExplosionHandle(level);
	}

	/**
	 * Processes a batch of detonating TNTs within the configured CPU time budget.
	 *
	 * @return DetonationStats summarizing clusters processed and blocks destroyed.
	 */
	public DetonationStats solveBatch(
			double[] detX, double[] detY, double[] detZ, float[] detPower, int count,
			VirtualTntManager virtualTnt,
			long deadlineNanos
	) {
		if (count <= 0) {
			return DetonationStats.EMPTY;
		}

		OptiTntConfig cfg = OptiTntConfig.get();
		clusterGrid.clear();
		activeClusters.clear();
		sectionMasks.clear();
		chunkCache.clear();

		// 1. Dynamic Adaptive Spatial Super-Cluster Batching (calibrated against vanilla benchmarks):
		double baseCell = cfg.dedupClusterSize;
		double dynamicCell = baseCell;
		if (count > 10000) {
			dynamicCell = Math.max(baseCell, 6.5);
		} else if (count > 4000) {
			dynamicCell = Math.max(baseCell, 4.5);
		} else if (count > 1200) {
			dynamicCell = Math.max(baseCell, 2.75);
		} else if (count > 350) {
			dynamicCell = Math.max(baseCell, 1.5);
		}

		double invCell = 1.0 / dynamicCell;
		for (int i = 0; i < count; i++) {
			double x = detX[i];
			double y = detY[i];
			double z = detZ[i];
			float power = detPower[i];

			int gx = Mth.floor(x * invCell);
			int gy = Mth.floor(y * invCell);
			int gz = Mth.floor(z * invCell);
			long key = packGridKey(gx, gy, gz);

			BlastCluster cluster = clusterGrid.get(key);
			if (cluster == null) {
				cluster = new BlastCluster(x, y, z, power);
				clusterGrid.put(key, cluster);
				activeClusters.add(cluster);
			} else {
				cluster.merge(x, y, z, power);
			}
		}

		int clusterCount = activeClusters.size();
		for (int i = 0; i < clusterCount; i++) {
			activeClusters.get(i).finalizeCluster();
		}

		// Uniform Fisher-Yates shuffle across all detonation clusters so per-tick time budgeting
		// processes explosions evenly around the entire 360° blast perimeter
		RandomSource random = level.getRandom();
		for (int i = clusterCount - 1; i > 0; i--) {
			int j = random.nextInt(i + 1);
			BlastCluster tmp = activeClusters.get(i);
			activeClusters.set(i, activeClusters.get(j));
			activeClusters.set(j, tmp);
		}

		// Choose adaptive ray density based on detonation intensity this tick
		RayTable rays;
		if (clusterCount < 35 && count < 150) {
			rays = RAYS_HIGH;
		} else if (clusterCount < 140) {
			rays = RAYS_MEDIUM;
		} else {
			rays = RAYS_LOW;
		}

		// 2. Fast section-cached raycasting directly into per-section long[64] bitmasks
		int minY = VersionCompat.getMinY(level);
		int maxY = VersionCompat.getMaxY(level);
		ServerChunkCache chunkSource = level.getChunkSource();

		double minAx = Double.POSITIVE_INFINITY, minAy = Double.POSITIVE_INFINITY, minAz = Double.POSITIVE_INFINITY;
		double maxAx = Double.NEGATIVE_INFINITY, maxAy = Double.NEGATIVE_INFINITY, maxAz = Double.NEGATIVE_INFINITY;

		int solvedClusters = 0;
		int solvedRawDetonations = 0;
		for (int cIdx = 0; cIdx < clusterCount; cIdx++) {
			// Check time budget periodically after guaranteeing at least 4 clusters run
			if (cIdx >= 4 && (cIdx & 3) == 0 && System.nanoTime() >= deadlineNanos) {
				// NEVER drop unsolved clusters! Re-queue them with fuse=1 so every part of the
				// 360° shockwave front detonates smoothly on the very next tick.
				for (int rem = cIdx; rem < clusterCount; rem++) {
					BlastCluster deferred = activeClusters.get(rem);
					virtualTnt.requeueDeferredCluster(
							deferred.x, deferred.y - 0.0625, deferred.z, deferred.effectivePower);
				}
				break;
			}

			BlastCluster c = activeClusters.get(cIdx);
			solvedClusters++;
			solvedRawDetonations += c.mergedCount;

			double cx = c.x;
			double cy = c.y;
			double cz = c.z;
			float power = c.effectivePower;

			if (cx < minAx) minAx = cx;
			if (cy < minAy) minAy = cy;
			if (cz < minAz) minAz = cz;
			if (cx > maxAx) maxAx = cx;
			if (cy > maxAy) maxAy = cy;
			if (cz > maxAz) maxAz = cz;

			castClusterRays(cx, cy, cz, power, rays, random, chunkSource, minY, maxY);

			// 3. Apply outward blast impulse to nearby active Virtual TNTs (preserves authentic vanilla chain-spread!)
			virtualTnt.applyBlastImpulse(cx, cy, cz, power * 2.0, c.knockbackMultiplier);
		}

		// Trim activeClusters to actually solved clusters for downstream effects
		List<BlastCluster> solvedList = solvedClusters == clusterCount
				? activeClusters
				: activeClusters.subList(0, solvedClusters);

		// 4. Entity knockback/damage BEFORE spawning block drops (matches vanilla ServerExplosion order!)
		if (solvedClusters > 0 && minAx <= maxAx) {
			batchExplosion.update(
					(minAx + maxAx) * 0.5,
					(minAy + maxAy) * 0.5,
					(minAz + maxAz) * 0.5,
					4.0F
			);
			applyEntityEffects(solvedList, minAx, minAy, minAz, maxAx, maxAy, maxAz);
			emitBudgetedAudioVisuals(solvedList, cfg);
		}

		// 5. Direct write into LevelChunkSections + chain-reaction TNT ignition + aggregated drops
		int destroyedBlocks = applicator.applySectionMasks(sectionMasks, solvedList, virtualTnt);

		return new DetonationStats(solvedRawDetonations, solvedClusters, destroyedBlocks);
	}

	private void castClusterRays(
			double originX, double originY, double originZ,
			float power,
			RayTable rays,
			RandomSource random,
			ServerChunkCache chunkSource,
			int minY, int maxY
	) {
		final double[] rdx = rays.dx;
		final double[] rdy = rays.dy;
		final double[] rdz = rays.dz;
		final int rayCount = rays.count;

		LevelChunk lastChunk = null;
		long lastChunkKey = Long.MIN_VALUE;
		long lastSecKey = Long.MIN_VALUE;
		long[] lastMask = null;

		// Adaptive ray step multiplier for large super-clusters:
		// step 0.6 instead of 0.3 when power >= 6.0 (2x faster while still never skipping a 1-block wall!)
		final double stepMult = power >= 6.0F ? 2.0 : 1.0;
		final float baseAirDecay = (float) (0.22500001 * stepMult);

		for (int r = 0; r < rayCount; r++) {
			final double stepX = rdx[r] * stepMult;
			final double stepY = rdy[r] * stepMult;
			final double stepZ = rdz[r] * stepMult;

			float strength = power * (0.7F + random.nextFloat() * 0.6F);
			double px = originX;
			double py = originY;
			double pz = originZ;

			int lastBx = Integer.MIN_VALUE;
			int lastBy = Integer.MIN_VALUE;
			int lastBz = Integer.MIN_VALUE;
			float cachedDecay = 0.0F;
			boolean cachedDestructible = false;
			boolean inEmptyAir = false;

			while (strength > 0.0F) {
				int bx = Mth.floor(px);
				int by = Mth.floor(py);
				int bz = Mth.floor(pz);

				if (by < minY || by > maxY) {
					break;
				}

				if (bx != lastBx || by != lastBy || bz != lastBz) {
					lastBx = bx;
					lastBy = by;
					lastBz = bz;
					inEmptyAir = false;

					int cx = bx >> 4;
					int cy = by >> 4;
					int cz = bz >> 4;
					long secKey = SectionPos.asLong(cx, cy, cz);

					if (secKey != lastSecKey) {
						lastSecKey = secKey;
						lastMask = sectionMasks.get(secKey);
					}

					int lx = bx & 15;
					int ly = by & 15;
					int lz = bz & 15;
					int bitIdx = (ly << 8) | (lz << 4) | lx;
					int wordIdx = bitIdx >> 6;
					long bitMask = 1L << (bitIdx & 63);

					// Short-circuit: if already marked destroyed in this tick's batch, treat as air!
					if (lastMask != null && (lastMask[wordIdx] & bitMask) != 0L) {
						cachedDecay = 0.0F;
						cachedDestructible = false;
						inEmptyAir = true;
					} else {
						long chunkKey = VersionCompat.packChunkPos(cx, cz);
						if (chunkKey != lastChunkKey) {
							lastChunkKey = chunkKey;
							lastChunk = chunkCache.get(chunkKey);
							if (lastChunk == null) {
								lastChunk = chunkSource.getChunkNow(cx, cz);
								if (lastChunk != null) {
									chunkCache.put(chunkKey, lastChunk);
								}
							}
						}

						if (lastChunk == null) {
							break;
						}

						int secIdx = level.getSectionIndexFromSectionY(cy);
						LevelChunkSection[] sections = lastChunk.getSections();
						if (secIdx < 0 || secIdx >= sections.length) {
							break;
						}
						LevelChunkSection section = sections[secIdx];
						if (section.hasOnlyAir()) {
							cachedDecay = 0.0F;
							cachedDestructible = false;
							inEmptyAir = true;
						} else {
							BlockState state = section.getBlockState(lx, ly, lz);
							if (state.isAir()) {
								cachedDecay = 0.0F;
								cachedDestructible = false;
								inEmptyAir = true;
							} else {
								float resistance = state.getBlock().getExplosionResistance();
								if (state.getBlock().defaultDestroyTime() < 0.0F) {
									resistance = 3600000.0F;
								}
								FluidState fluid = state.getFluidState();
								if (!fluid.isEmpty()) {
									resistance = Math.max(resistance, fluid.getExplosionResistance());
								}
								// Bedrock / indestructible blocks have resistance >= 3,600,000
								cachedDecay = (resistance + 0.3F) * 0.3F;
								cachedDestructible = resistance < 1200.0F;
							}
						}
					}
				}

				strength -= cachedDecay;
				if (strength > 0.0F && cachedDestructible) {
					int cx = bx >> 4;
					int cy = by >> 4;
					int cz = bz >> 4;
					long secKey = SectionPos.asLong(cx, cy, cz);
					if (secKey != lastSecKey || lastMask == null) {
						lastSecKey = secKey;
						lastMask = sectionMasks.get(secKey);
						if (lastMask == null) {
							lastMask = new long[64];
							sectionMasks.put(secKey, lastMask);
						}
					}
					int bitIdx = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
					lastMask[bitIdx >> 6] |= (1L << (bitIdx & 63));
					cachedDecay = 0.0F;
					cachedDestructible = false;
					inEmptyAir = true;
				}

				// Fast-march through empty/already-destroyed air (2x stride in air for super-clusters)
				if (inEmptyAir && stepMult == 1.0 && power >= 5.0F) {
					px += stepX * 2.0;
					py += stepY * 2.0;
					pz += stepZ * 2.0;
					strength -= baseAirDecay * 2.0F;
				} else {
					px += stepX;
					py += stepY;
					pz += stepZ;
					strength -= baseAirDecay;
				}
			}
		}
	}

	void applyEntityEffects(List<BlastCluster> clusters,
	                        double minAx, double minAy, double minAz,
	                        double maxAx, double maxAy, double maxAz) {
		batchExplosion.update(
				(minAx + maxAx) * 0.5,
				(minAy + maxAy) * 0.5,
				(minAz + maxAz) * 0.5,
				4.0F
		);
		Explosion exp = batchExplosion.asExplosion();
		double pad = 9.0;
		AABB searchBox = new AABB(minAx - pad, minAy - pad, minAz - pad, maxAx + pad, maxAy + pad, maxAz + pad);
		List<Entity> entities = level.getEntities((Entity) null, searchBox,
				e -> !(e instanceof PrimedTnt) && !e.ignoreExplosion(exp));
		if (entities.isEmpty()) {
			return;
		}

		// Sample up to 32 representative clusters if huge tick to keep entity loop O(1)
		int step = Math.max(1, clusters.size() / 32);
		for (int ei = 0; ei < entities.size(); ei++) {
			Entity entity = entities.get(ei);
			double ex = entity.getX();
			double ey = entity.getEyeY();
			double ez = entity.getZ();

			double pushX = 0.0;
			double pushY = 0.0;
			double pushZ = 0.0;
			float maxDamage = 0.0F;

			for (int ci = 0; ci < clusters.size(); ci += step) {
				BlastCluster c = clusters.get(ci);
				// Vanilla knockback range is 2 * radius (8 blocks for TNT; slightly larger for merged super-clusters)
				double doubleRadius = Math.max(8.0, c.effectivePower * 1.6);
				double dx = ex - c.x;
				double dy = ey - c.y;
				double dz = ez - c.z;
				double distSq = dx * dx + dy * dy + dz * dz;
				if (distSq >= doubleRadius * doubleRadius || distSq < 1.0E-6) {
					continue;
				}
				double dist = Math.sqrt(distSq);
				double singleImpact = (1.0 - dist / doubleRadius) * 0.95;
				double invDist = 1.0 / dist;

				// Preserve stacked knockback for TNT player-launchers & cannons (N merged TNTs = N x knockback!)
				double stackWeight = (double) c.mergedCount * step;
				pushX += dx * invDist * singleImpact * stackWeight;
				pushY += dy * invDist * singleImpact * stackWeight;
				pushZ += dz * invDist * singleImpact * stackWeight;

				float dmg = (float) ((singleImpact * singleImpact + singleImpact) / 2.0 * 7.0 * doubleRadius + 1.0);
				if (dmg > maxDamage) {
					maxDamage = dmg;
				}
			}

			if (maxDamage > 0.0F) {
				VersionCompat.hurtFromExplosion(entity, level, exp, Math.min(maxDamage, 65.0F));
			}
			double pushSq = pushX * pushX + pushY * pushY + pushZ * pushZ;
			if (pushSq > 1.0E-4) {
				// Respect vanilla spectator / creative-flying immunity to explosion knockback
				if (entity instanceof ServerPlayer sp) {
					if (sp.isSpectator() || (sp.isCreative() && sp.getAbilities().flying)) {
						continue;
					}
				}
				// High safety cap (40 blocks/tick) lets 100+ TNT water player-launchers shoot players sky-high
				// just like vanilla while preventing NaN/overflow on 50,000 TNTs!
				if (pushSq > 1600.0) {
					double scale = 40.0 / Math.sqrt(pushSq);
					pushX *= scale;
					pushY *= scale;
					pushZ *= scale;
				}
				VersionCompat.pushFromExplosion(entity, new Vec3(pushX, pushY, pushZ));
				// CRITICAL: ServerPlayer does NOT sync its own velocity via needsSync — we MUST send
				// ClientboundSetEntityMotionPacket directly to the player's connection (just like vanilla explode!)
				if (entity instanceof ServerPlayer sp) {
					VersionCompat.sendEntityMotionPacket(sp);
				}
			}
		}
	}

	void emitBudgetedAudioVisuals(List<BlastCluster> clusters, OptiTntConfig cfg) {
		int count = clusters.size();
		if (count == 0) return;

		// Aggregated sounds (maxSoundsPerTick)
		int soundBudget = Math.min(cfg.maxSoundsPerTick, count);
		if (soundBudget > 0) {
			int stride = Math.max(1, count / soundBudget);
			for (int i = 0, sent = 0; i < count && sent < soundBudget; i += stride, sent++) {
				BlastCluster c = clusters.get(i);
				float pitch = (1.0F + (level.getRandom().nextFloat() - level.getRandom().nextFloat()) * 0.2F) * 0.7F;
				float volume = Math.min(6.0F, 3.5F + (float) Math.log1p(c.mergedCount) * 0.6F);
				VersionCompat.playExplosionSound(level, c.x, c.y, c.z, volume, pitch);
			}
		}

		// Rich client-side explosion particle burst via ONE compact S2C packet (governed by SmartParticleManager)
		if (cfg.particleIntensity > 0.0F && cfg.maxExplosionParticlesPerTick > 0) {
			List<ServerPlayer> players = level.players();
			if (!players.isEmpty()) {
				int maxPayload = Math.min(count, ExplosionEffectsPayload.MAX_CLUSTERS_PER_PACKET);
				int stride = Math.max(1, count / maxPayload);
				float[] px = new float[maxPayload];
				float[] py = new float[maxPayload];
				float[] pz = new float[maxPayload];
				float[] pp = new float[maxPayload];
				short[] pm = new short[maxPayload];

				int out = 0;
				for (int i = 0; i < count && out < maxPayload; i += stride) {
					BlastCluster c = clusters.get(i);
					px[out] = (float) c.x;
					py[out] = (float) c.y;
					pz[out] = (float) c.z;
					pp[out] = c.effectivePower;
					pm[out] = (short) Math.min(Short.MAX_VALUE, c.mergedCount);
					out++;
				}

				ExplosionEffectsPayload payload = new ExplosionEffectsPayload(out, px, py, pz, pp, pm);
				boolean anyVanillaClient = false;
				for (int i = 0; i < players.size(); i++) {
					ServerPlayer player = players.get(i);
					if (ServerPlayNetworking.canSend(player, ExplosionEffectsPayload.TYPE)) {
						ServerPlayNetworking.send(player, payload);
					} else {
						anyVanillaClient = true;
					}
				}

				// Graceful fallback for vanilla clients without OptiTNT installed
				if (anyVanillaClient) {
					int fallbackBudget = Math.min(24, out);
					int fStride = Math.max(1, out / Math.max(1, fallbackBudget));
					for (int i = 0, sent = 0; i < out && sent < fallbackBudget; i += fStride, sent++) {
						level.sendParticles(
								pm[i] >= 3 ? ParticleTypes.EXPLOSION_EMITTER : ParticleTypes.EXPLOSION,
								px[i], py[i] + 0.5, pz[i],
								2, 0.7, 0.7, 0.7, 0.0
						);
					}
				}
			}
		}
	}

	private static long packGridKey(int x, int y, int z) {
		// 21 bits X, 21 bits Z, 22 bits Y
		return ((long) (x & 0x1FFFFF) << 43) | ((long) (z & 0x1FFFFF) << 22) | ((long) (y & 0x3FFFFF));
	}

	private static RayTable buildRayTable(int grid) {
		int surfaceCount = grid * grid * grid - Math.max(0, (grid - 2) * (grid - 2) * (grid - 2));
		double[] dx = new double[surfaceCount];
		double[] dy = new double[surfaceCount];
		double[] dz = new double[surfaceCount];
		float invMax = 1.0F / (float) (grid - 1);
		int idx = 0;
		for (int ix = 0; ix < grid; ix++) {
			for (int iy = 0; iy < grid; iy++) {
				for (int iz = 0; iz < grid; iz++) {
					if (ix == 0 || ix == grid - 1 || iy == 0 || iy == grid - 1 || iz == 0 || iz == grid - 1) {
						double vx = ix * invMax * 2.0 - 1.0;
						double vy = iy * invMax * 2.0 - 1.0;
						double vz = iz * invMax * 2.0 - 1.0;
						double len = Math.sqrt(vx * vx + vy * vy + vz * vz);
						dx[idx] = (vx / len) * 0.3;
						dy[idx] = (vy / len) * 0.3;
						dz[idx] = (vz / len) * 0.3;
						idx++;
					}
				}
			}
		}
		return new RayTable(dx, dy, dz, idx);
	}

	private record RayTable(double[] dx, double[] dy, double[] dz, int count) {
	}

	public static final class BlastCluster {
		public double x;
		public double y;
		public double z;
		private float maxPower;
		public int mergedCount;
		public float effectivePower;
		public double knockbackMultiplier;

		BlastCluster(double x, double y, double z, float power) {
			this.x = x;
			this.y = y;
			this.z = z;
			this.maxPower = power;
			this.mergedCount = 1;
		}

		void merge(double ox, double oy, double oz, float power) {
			this.x += ox;
			this.y += oy;
			this.z += oz;
			if (power > this.maxPower) {
				this.maxPower = power;
			}
			this.mergedCount++;
		}

		void finalizeCluster() {
			if (mergedCount > 1) {
				double inv = 1.0 / mergedCount;
				x *= inv;
				y *= inv;
				z *= inv;
				// Calibrated damped cube-root volumetric energy scaling (R ~ R0 * N^0.265):
				// Tuned against live A/B solid-stone benchmarks (1k / 3.4k / 15.6k TNT) to match vanilla crater volumes
				// while keeping explosive super-cluster speed and zero backlog!
				effectivePower = Math.min(16.0F, maxPower * (float) Math.pow(mergedCount, 0.265));
				knockbackMultiplier = Math.min(3.0, 1.0 + Math.log1p(mergedCount - 1) * 0.45);
			} else {
				effectivePower = maxPower;
				knockbackMultiplier = 1.0;
			}
		}
	}

	public record DetonationStats(int rawDetonations, int clustersSolved, int blocksDestroyed) {
		public static final DetonationStats EMPTY = new DetonationStats(0, 0, 0);
	}
}
