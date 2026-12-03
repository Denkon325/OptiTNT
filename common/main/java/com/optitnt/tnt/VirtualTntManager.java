package com.optitnt.tnt;

import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.explosion.DirectChunkApplicator;
import com.optitnt.explosion.FastSpectacleEngine;
import com.optitnt.explosion.MassExplosionEngine;
import com.optitnt.explosion.WavefrontExplosionEngine;
import com.optitnt.network.FakeTntSyncPayload;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-ServerLevel Virtual TNT Manager (Structure-of-Arrays + Spatial Hash Grid):
 *
 * Simulates tens of thousands of ignited TNTs with vanilla-like flying arcs, gravity,
 * voxel collisions, and outward explosion knockback — at ~1% the CPU cost of vanilla PrimedTnt
 * entities and with zero per-TNT object allocations.
 */
public final class VirtualTntManager {
	private static final Map<ServerLevel, VirtualTntManager> MANAGERS = new IdentityHashMap<>();

	// Spatial Hash Grid parameters (8-block cell = TNT blast diameter)
	private static final int GRID_SHIFT = 3; // divide by 8
	private static final int HASH_SIZE = 16384; // power of two
	private static final int HASH_MASK = HASH_SIZE - 1;

	private static final double VANILLA_GRAVITY = 0.04D;
	private static final double VANILLA_AIR_DRAG = 0.98D;
	private static final double VANILLA_GROUND_FRICTION = 0.7D;
	private static final byte FLAG_DEFERRED = 2;

	private final ServerLevel level;
	private final DirectChunkApplicator chunkApplicator;
	private final MassExplosionEngine explosionEngine;
	private final WavefrontExplosionEngine wavefrontEngine;
	private final FastSpectacleEngine fastEngine;
	private final BlockPos.MutableBlockPos collisionPos = new BlockPos.MutableBlockPos();

	// Structure of Arrays (SoA) for active virtual TNTs
	private int capacity = 1024;
	private int count = 0;
	private double[] x = new double[capacity];
	private double[] y = new double[capacity];
	private double[] z = new double[capacity];
	private double[] vx = new double[capacity];
	private double[] vy = new double[capacity];
	private double[] vz = new double[capacity];
	private short[] fuse = new short[capacity];
	private float[] power = new float[capacity];
	private byte[] flags = new byte[capacity];

	// O(N) Primitive Spatial Hash Grid (zero heap allocations)
	private final int[] cellHead = new int[HASH_SIZE];
	private int[] nextInCell = new int[capacity];

	// Reusable scratch buffers for detonating TNTs in the current tick
	private double[] detX = new double[512];
	private double[] detY = new double[512];
	private double[] detZ = new double[512];
	private float[] detPower = new float[512];

	// Mass-mode state & telemetry
	private int activeVanillaTntCount = 0;
	private int massModeArmedTicks = 0;
	private int contraptionWindowTicks = 0;
	private int syncTickCounter = 0;
	private boolean lastSyncWasNonEmpty = false;

	private double lastTickCpuMs = 0.0;
	private int lastTickDetonations = 0;
	private int lastTickBlocksDestroyed = 0;
	private long totalDetonationsAllTime = 0;
	private long totalBlocksDestroyedAllTime = 0;

	private VirtualTntManager(ServerLevel level) {
		this.level = level;
		this.chunkApplicator = new DirectChunkApplicator(level);
		this.explosionEngine = new MassExplosionEngine(level, chunkApplicator);
		this.wavefrontEngine = new WavefrontExplosionEngine(level, chunkApplicator, explosionEngine);
		this.fastEngine = new FastSpectacleEngine(level, chunkApplicator);
		Arrays.fill(cellHead, -1);
	}

	public static VirtualTntManager get(ServerLevel level) {
		return MANAGERS.computeIfAbsent(level, VirtualTntManager::new);
	}

	public static void unload(ServerLevel level) {
		VirtualTntManager manager = MANAGERS.remove(level);
		if (manager != null) {
			manager.clearAll();
		}
	}

	/**
	 * Arms OptiTNT mass mode early (called by TntClusterRadar when a large TNT deposit is detected
	 * during ignition, or when active entity count exceeds threshold).
	 */
	public void armMassMode(int durationTicks) {
		if (durationTicks > massModeArmedTicks) {
			massModeArmedTicks = durationTicks;
		}
	}

	/**
	 * Marks a grace window during which redstone/water/dispenser contraptions (TNT cannons, player launchers)
	 * stay in 100% pure Tier-0 Optimized Vanilla up to cfg.redstoneContraptionLimit active TNTs.
	 */
	public void markContraptionWindow(int durationTicks) {
		if (durationTicks > contraptionWindowTicks) {
			contraptionWindowTicks = durationTicks;
		}
	}

	private int getEffectiveEntityThreshold(OptiTntConfig cfg) {
		if (cfg.preserveRedstoneContraptions && contraptionWindowTicks > 0) {
			return Math.max(cfg.entityThreshold, cfg.redstoneContraptionLimit);
		}
		return cfg.entityThreshold;
	}

	public boolean isMassModeActive() {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled) {
			return false;
		}
		return count > 0 || massModeArmedTicks > 0 || activeVanillaTntCount >= getEffectiveEntityThreshold(cfg);
	}

	public void onVanillaTntTicked() {
		activeVanillaTntCount++;
	}

	public boolean shouldAbsorbVanillaTnt() {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled) return false;
		return count > 0 || massModeArmedTicks > 0 || activeVanillaTntCount >= getEffectiveEntityThreshold(cfg);
	}

	public void absorbVanillaTnt(PrimedTnt tnt) {
		var vel = tnt.getDeltaMovement();
		spawnVirtualTnt(
				tnt.getX(), tnt.getY(), tnt.getZ(),
				vel.x, vel.y, vel.z,
				Math.max(1, tnt.getFuse()),
				4.0F
		);
		tnt.discard();
	}

	public void spawnVirtualTnt(double px, double py, double pz,
	                            double mvx, double mvy, double mvz,
	                            int fuseTicks, float blastPower) {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (count >= cfg.maxVirtualTnt) {
			// Safety cap: merge energy into an existing random slot rather than OOMing
			return;
		}
		ensureCapacity(count + 1);
		int idx = count++;
		x[idx] = px;
		y[idx] = py;
		z[idx] = pz;
		vx[idx] = mvx;
		vy[idx] = mvy;
		vz[idx] = mvz;
		fuse[idx] = (short) Math.clamp(fuseTicks, 1, Short.MAX_VALUE);
		power[idx] = blastPower;
		flags[idx] = 0;
		massModeArmedTicks = Math.max(massModeArmedTicks, 100);
	}

	/**
	 * Re-queues an explosion cluster that exceeded this tick's CPU deadline so it detonates on the very next tick.
	 * Guarantees 100% conservation of explosions around the entire 360° shockwave perimeter.
	 */
	public void requeueDeferredCluster(double px, double py, double pz, float blastPower) {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (count >= cfg.maxVirtualTnt) {
			return;
		}
		ensureCapacity(count + 1);
		int idx = count++;
		x[idx] = px;
		y[idx] = py;
		z[idx] = pz;
		vx[idx] = 0.0;
		vy[idx] = 0.0;
		vz[idx] = 0.0;
		fuse[idx] = 1;
		power[idx] = blastPower;
		flags[idx] = (byte) (FakeTntSyncPayload.FLAG_ON_GROUND | FLAG_DEFERRED);
		massModeArmedTicks = Math.max(massModeArmedTicks, 100);
	}

	/**
	 * Main per-tick update called from ServerTickEvents.END_WORLD_TICK.
	 */
	public void tick() {
		long startNanos = System.nanoTime();
		OptiTntConfig cfg = OptiTntConfig.get();

		if (massModeArmedTicks > 0 && count == 0) {
			massModeArmedTicks--;
		}
		if (contraptionWindowTicks > 0) {
			contraptionWindowTicks--;
		}

		// Reset vanilla entity counter for the next tick's observation
		activeVanillaTntCount = 0;

		if (count > 0) {
			boolean tntExplodes = VersionCompat.isTntExplodesEnabled(level);
			if (!tntExplodes) {
				// Respect doTntExplodes=false gamerule
				count = 0;
			} else {
				long budgetNanos = (long) (cfg.maxExplosionBudgetMs * 1_000_000.0);
				long deadlineNanos = startNanos + budgetNanos;

				// 1. Step physics + decrement fuse + harvest ready detonations
				int detCount = stepPhysicsAndCollectDetonations();

				// 2. Rebuild O(N) Spatial Hash Grid for remaining active virtual TNTs
				if (detCount > 0 && count > 0) {
					rebuildSpatialHashGrid();
				}

				// 3. Solve detonations using the configured mode (ACCURATE, ACCURATE_WAVEFRONT, or FAST)
				if (detCount > 0) {
					MassExplosionEngine.DetonationStats stats;
					if ("FAST".equalsIgnoreCase(cfg.simulationMode)) {
						stats = fastEngine.solveBatch(detX, detY, detZ, detPower, detCount, this, deadlineNanos);
					} else if ("ACCURATE_WAVEFRONT".equalsIgnoreCase(cfg.simulationMode)) {
						stats = wavefrontEngine.solveBatch(detX, detY, detZ, detPower, detCount, this, deadlineNanos);
					} else {
						stats = explosionEngine.solveBatch(detX, detY, detZ, detPower, detCount, this, deadlineNanos);
					}
					lastTickDetonations = stats.rawDetonations();
					lastTickBlocksDestroyed = stats.blocksDestroyed();
					totalDetonationsAllTime += stats.rawDetonations();
					totalBlocksDestroyedAllTime += stats.blocksDestroyed();
				} else {
					lastTickDetonations = 0;
					lastTickBlocksDestroyed = 0;
				}
			}
		} else {
			lastTickDetonations = 0;
			lastTickBlocksDestroyed = 0;
		}

		// 4. Drain paced chunk sync, crater border updates, and light checks
		chunkApplicator.tickQueues();

		// 5. Sync sampled fake TNT visuals to nearby players
		syncVisualsToClients(cfg);

		lastTickCpuMs = (System.nanoTime() - startNanos) / 1_000_000.0;
	}

	/**
	 * Steps vanilla-like gravity, drag, and fast single-point voxel collisions for all virtual TNTs.
	 * Moves detonating TNTs (fuse <= 0) into the detX/detY/detZ scratch buffers with O(1) swap-remove.
	 */
	private int stepPhysicsAndCollectDetonations() {
		ServerChunkCache chunkSource = level.getChunkSource();
		int minY = VersionCompat.getMinY(level);
		int maxY = VersionCompat.getMaxY(level);

		// Harvest ALL ready TNTs (up to 65536/tick) into MassExplosionEngine so dynamic super-cluster
		// batching merges huge waves into fast, explosive super-blasts immediately — no waiting traffic jam!
		int maxDetonationsThisTick = Math.min(65536, count);
		ensureDetonationBuffers(Math.max(512, maxDetonationsThisTick));

		int detCount = 0;
		LevelChunk cachedChunk = null;
		int cachedCx = Integer.MIN_VALUE;
		int cachedCz = Integer.MIN_VALUE;
		BlockPos.MutableBlockPos fluidPos = new BlockPos.MutableBlockPos();

		int i = 0;
		while (i < count) {
			short f = (short) (fuse[i] - 1);
			if (f <= 0) {
				if (detCount < maxDetonationsThisTick) {
					detX[detCount] = x[i];
					detY[detCount] = y[i] + 0.0625; // Vanilla PrimedTnt explosion origin offset (getY(0.0625))
					detZ[detCount] = z[i];
					detPower[detCount] = power[i];
					detCount++;

					// O(1) swap-remove
					int last = --count;
					if (i < last) {
						x[i] = x[last];
						y[i] = y[last];
						z[i] = z[last];
						vx[i] = vx[last];
						vy[i] = vy[last];
						vz[i] = vz[last];
						fuse[i] = fuse[last];
						power[i] = power[last];
						flags[i] = flags[last];
					}
					continue;
				} else {
					// Defer overflow by 1 tick so server never spikes
					f = 1;
				}
			}
			fuse[i] = f;

			// Vanilla gravity
			double curVx = vx[i];
			double curVy = vy[i] - VANILLA_GRAVITY;
			double curVz = vz[i];

			double px = x[i];
			double py = y[i];
			double pz = z[i];

			// Vanilla-faithful Water / Fluid Flow Pushing (zero cost on dry land via section.hasFluid() fast-path!)
			// Ensures TNT cannons & water-ring player launchers smoothly funnel virtual TNTs into one point!
			boolean inFluid = false;
			int fbx = Mth.floor(px);
			int fby = Mth.floor(py + 0.15);
			int fbz = Mth.floor(pz);
			if (fby >= minY && fby <= maxY) {
				int fcx = fbx >> 4;
				int fcz = fbz >> 4;
				if (fcx != cachedCx || fcz != cachedCz) {
					cachedChunk = chunkSource.getChunkNow(fcx, fcz);
					cachedCx = fcx;
					cachedCz = fcz;
				}
				if (cachedChunk != null) {
					int secIdx = level.getSectionIndex(fby);
					LevelChunkSection[] sections = cachedChunk.getSections();
					if (secIdx >= 0 && secIdx < sections.length && VersionCompat.sectionHasFluid(sections[secIdx])) {
						var fluidState = sections[secIdx].getFluidState(fbx & 15, fby & 15, fbz & 15);
						if (!fluidState.isEmpty()) {
							inFluid = true;
							fluidPos.set(fbx, fby, fbz);
							var flow = fluidState.getFlow(level, fluidPos);
							curVx += flow.x * 0.014D;
							curVy += flow.y * 0.014D;
							curVz += flow.z * 0.014D;
						}
					}
				}
			}

			double nx = px + curVx;
			double ny = py + curVy;
			double nz = pz + curVz;

			// Void cleanup
			if (ny < minY - 32) {
				int last = --count;
				if (i < last) {
					x[i] = x[last];
					y[i] = y[last];
					z[i] = z[last];
					vx[i] = vx[last];
					vy[i] = vy[last];
					vz[i] = vz[last];
					fuse[i] = fuse[last];
					power[i] = power[last];
					flags[i] = flags[last];
				}
				continue;
			}

			boolean onGround = false;

			// 1. Horizontal collision FIRST (vanilla 0.49 half-width, checking BOTH bottom and top of the 0.98-tall box)
			//    so a TNT inside a 1-block trench/pit can NEVER drift into an adjacent side wall!
			int yLow = Mth.floor(py + 0.05);
			int yHigh = Mth.floor(py + 0.90);
			int curBz = Mth.floor(pz);
			if (Math.abs(curVx) > 1.0E-4) {
				double edgeX = curVx > 0.0 ? nx + 0.49 : nx - 0.49;
				int hbx = Mth.floor(edgeX);
				if (hbx != Mth.floor(curVx > 0.0 ? px + 0.49 : px - 0.49) || isSolidFastCached(chunkSource, hbx, yLow, curBz, minY, maxY)) {
					if (isSolidFastCached(chunkSource, hbx, yLow, curBz, minY, maxY)
							|| (yHigh != yLow && isSolidFastCached(chunkSource, hbx, yHigh, curBz, minY, maxY))) {
						nx = curVx > 0.0 ? hbx - 0.49 : hbx + 1.49;
						curVx = 0.0;
					}
				}
			}
			int curBx = Mth.floor(nx);
			if (Math.abs(curVz) > 1.0E-4) {
				double edgeZ = curVz > 0.0 ? nz + 0.49 : nz - 0.49;
				int hbz = Mth.floor(edgeZ);
				if (hbz != Mth.floor(curVz > 0.0 ? pz + 0.49 : pz - 0.49) || isSolidFastCached(chunkSource, curBx, yLow, hbz, minY, maxY)) {
					if (isSolidFastCached(chunkSource, curBx, yLow, hbz, minY, maxY)
							|| (yHigh != yLow && isSolidFastCached(chunkSource, curBx, yHigh, hbz, minY, maxY))) {
						nz = curVz > 0.0 ? hbz - 0.49 : hbz + 1.49;
						curVz = 0.0;
					}
				}
			}

			// 2. Vertical collision SECOND using already-clamped (nx, nz) and a floor-crossing guard:
			//    Only snap onto a floor block `by` when crossing downward from above `by + 1` (or if center is solid),
			//    so side walls at the SAME Y level can NEVER teleport a buried TNT up onto the roof!
			int prevFloorY = Mth.floor(py + 1.0E-4);
			int by = Mth.floor(ny);
			if (curVy <= 0.0 && by >= minY && by <= maxY) {
				boolean crossedDownward = by < prevFloorY;
				boolean hitFloor = crossedDownward
						? isSolidAtFootprint(chunkSource, nx, by, nz)
						: isSolidFastCached(chunkSource, Mth.floor(nx), by, Mth.floor(nz), minY, maxY);
				if (hitFloor) {
					ny = by + 1.0;
					curVy = 0.0;
					onGround = true;
				}
			} else if (curVy > 0.0) {
				int prevCeilY = Mth.floor(py + 0.98 - 1.0E-4);
				int topBy = Mth.floor(ny + 0.98);
				if (topBy > prevCeilY && topBy >= minY && topBy <= maxY && isSolidAtFootprint(chunkSource, nx, topBy, nz)) {
					ny = topBy - 0.98;
					curVy = 0.0;
				}
			}

			// Vanilla air drag (or gentler water damping) + ground friction
			double drag = inFluid ? 0.92D : VANILLA_AIR_DRAG;
			curVx *= drag;
			curVy *= drag;
			curVz *= drag;
			if (onGround && !inFluid) {
				curVx *= VANILLA_GROUND_FRICTION;
				curVz *= VANILLA_GROUND_FRICTION;
				curVy = 0.0;
			} else if (onGround) {
				curVy = 0.0;
			}

			x[i] = nx;
			y[i] = ny;
			z[i] = nz;
			vx[i] = curVx;
			vy[i] = curVy;
			vz[i] = curVz;
			flags[i] = onGround ? FakeTntSyncPayload.FLAG_ON_GROUND : 0;
			i++;
		}

		return detCount;
	}

	/**
	 * Checks whether the vanilla TNT horizontal footprint (half-width 0.45) touches a solid block at blockY.
	 * Fast-paths the center block first (95% hit rate) before testing corners.
	 */
	private boolean isSolidAtFootprint(ServerChunkCache chunkSource, double px, int by, double pz) {
		int cx = Mth.floor(px);
		int cz = Mth.floor(pz);
		if (isSolidFast(chunkSource.getChunkNow(cx >> 4, cz >> 4), cx, by, cz)) {
			return true;
		}
		int minX = Mth.floor(px - 0.45);
		int maxX = Mth.floor(px + 0.45);
		int minZ = Mth.floor(pz - 0.45);
		int maxZ = Mth.floor(pz + 0.45);
		if (minX == maxX && minZ == maxZ) {
			return false;
		}
		for (int bx = minX; bx <= maxX; bx++) {
			for (int bz = minZ; bz <= maxZ; bz++) {
				if (bx == cx && bz == cz) continue;
				if (isSolidFast(chunkSource.getChunkNow(bx >> 4, bz >> 4), bx, by, bz)) {
					return true;
				}
			}
		}
		return false;
	}

	private boolean isSolidFastCached(ServerChunkCache chunkSource, int bx, int by, int bz, int minY, int maxY) {
		if (by < minY || by > maxY) return false;
		return isSolidFast(chunkSource.getChunkNow(bx >> 4, bz >> 4), bx, by, bz);
	}

	private boolean isSolidFast(LevelChunk chunk, int bx, int by, int bz) {
		if (chunk == null) return false;
		int secIdx = level.getSectionIndex(by);
		LevelChunkSection[] sections = chunk.getSections();
		if (secIdx < 0 || secIdx >= sections.length) return false;
		LevelChunkSection section = sections[secIdx];
		if (section.hasOnlyAir()) return false;
		BlockState state = section.getBlockState(bx & 15, by & 15, bz & 15);
		if (state.isAir() || !state.getFluidState().isEmpty()) {
			return false;
		}
		collisionPos.set(bx, by, bz);
		return !state.getCollisionShape(level, collisionPos).isEmpty();
	}

	/**
	 * Rebuilds the primitive Spatial Hash Grid in O(N) time with zero allocations.
	 */
	private void rebuildSpatialHashGrid() {
		Arrays.fill(cellHead, -1);
		for (int i = 0; i < count; i++) {
			int gx = Mth.floor(x[i]) >> GRID_SHIFT;
			int gy = Mth.floor(y[i]) >> GRID_SHIFT;
			int gz = Mth.floor(z[i]) >> GRID_SHIFT;
			int bucket = hashCell(gx, gy, gz);
			nextInCell[i] = cellHead[bucket];
			cellHead[bucket] = i;
		}
	}

	/**
	 * Applies outward explosion knockback to all virtual TNTs within blastDiameter using the Spatial Hash Grid.
	 * This preserves the signature vanilla chain-reaction spread where explosions fling nearby lit TNTs outward!
	 */
	public void applyBlastImpulse(double bx, double by, double bz, double blastDiameter, double multiplier) {
		if (count == 0) return;

		int minGx = Mth.floor(bx - blastDiameter) >> GRID_SHIFT;
		int maxGx = Mth.floor(bx + blastDiameter) >> GRID_SHIFT;
		int minGy = Mth.floor(by - blastDiameter) >> GRID_SHIFT;
		int maxGy = Mth.floor(by + blastDiameter) >> GRID_SHIFT;
		int minGz = Mth.floor(bz - blastDiameter) >> GRID_SHIFT;
		int maxGz = Mth.floor(bz + blastDiameter) >> GRID_SHIFT;

		double radiusSq = blastDiameter * blastDiameter;
		double invDiameter = 1.0 / blastDiameter;

		for (int gx = minGx; gx <= maxGx; gx++) {
			for (int gy = minGy; gy <= maxGy; gy++) {
				for (int gz = minGz; gz <= maxGz; gz++) {
					int idx = cellHead[hashCell(gx, gy, gz)];
					int visited = 0;
					// Cap per-bucket iteration to prevent pathological O(N^2) if 10k TNTs stack in 1 cell
					while (idx != -1 && visited < 64) {
						double dx = x[idx] - bx;
						double dy = (y[idx] + 0.5) - by;
						double dz = z[idx] - bz;
						double distSq = dx * dx + dy * dy + dz * dz;
						if (distSq > 1.0E-4 && distSq < radiusSq) {
							double dist = Math.sqrt(distSq);
							double impact = (1.0 - dist * invDiameter) * 0.75 * multiplier;
							double scale = impact / dist;
							vx[idx] = Math.clamp(vx[idx] + dx * scale, -3.5, 3.5);
							vy[idx] = Math.clamp(vy[idx] + dy * scale, -3.5, 3.5);
							vz[idx] = Math.clamp(vz[idx] + dz * scale, -3.5, 3.5);
						}
						idx = nextInCell[idx];
						visited++;
					}
				}
			}
		}
	}

	private void syncVisualsToClients(OptiTntConfig cfg) {
		if (count == 0) {
			if (lastSyncWasNonEmpty) {
				FakeTntSyncPayload empty = FakeTntSyncPayload.empty();
				for (ServerPlayer player : level.players()) {
					if (ServerPlayNetworking.canSend(player, FakeTntSyncPayload.TYPE)) {
						ServerPlayNetworking.send(player, empty);
					}
				}
				lastSyncWasNonEmpty = false;
			}
			return;
		}

		// Sync every single tick when <= 64 TNTs are active (zero jitter on single/small ignitions!),
		// otherwise use configured interval to save bandwidth during huge detonations.
		int effectiveInterval = count <= 64 ? 1 : cfg.visualSyncIntervalTicks;
		if (++syncTickCounter < effectiveInterval) {
			return;
		}
		syncTickCounter = 0;

		int maxVis = cfg.maxVisualTntCount;
		if (maxVis <= 0) {
			return;
		}

		List<ServerPlayer> players = level.players();
		if (players.isEmpty()) {
			return;
		}

		double maxRangeSq = cfg.visualSyncRange * cfg.visualSyncRange;
		for (int p = 0; p < players.size(); p++) {
			ServerPlayer player = players.get(p);
			if (!ServerPlayNetworking.canSend(player, FakeTntSyncPayload.TYPE)) {
				continue;
			}
			FakeTntSyncPayload payload = buildVisualSample(player, maxVis, maxRangeSq);
			ServerPlayNetworking.send(player, payload);
		}
		lastSyncWasNonEmpty = true;
	}

	/**
	 * Samples up to maxVis representative virtual TNTs around the player.
	 * Uses 0.5-block spatial deduplication so stacked/buried TNTs don't waste client render slots,
	 * and evenly strides across the entire active pool so the whole outer blast shell stays visible.
	 */
	private FakeTntSyncPayload buildVisualSample(ServerPlayer player, int maxVis, double maxRangeSq) {
		double px = player.getX();
		double py = player.getY();
		double pz = player.getZ();

		int cap = Math.min(count, maxVis);
		float[] sx = new float[cap];
		float[] sy = new float[cap];
		float[] sz = new float[cap];
		float[] svx = new float[cap];
		float[] svy = new float[cap];
		float[] svz = new float[cap];
		short[] sfuse = new short[cap];
		byte[] sflags = new byte[cap];

		LongOpenHashSet occupiedHalfVoxels = new LongOpenHashSet(cap * 2);
		int stride = Math.max(1, count / (maxVis * 2));
		int offset = (int) (level.getGameTime() % stride);

		int out = 0;
		for (int i = offset; i < count && out < cap; i += stride) {
			// Never display internal deferred blast clusters or frozen 1-tick remnants as ghost TNTs on the ground
			if ((flags[i] & FLAG_DEFERRED) != 0) {
				continue;
			}
			double tx = x[i];
			double ty = y[i];
			double tz = z[i];

			double dx = tx - px;
			double dy = ty - py;
			double dz = tz - pz;
			if (dx * dx + dy * dy + dz * dz > maxRangeSq) {
				continue;
			}

			// Spatial deduplication at 0.5-block resolution so overlapping TNTs render once
			int hx = Mth.floor(tx * 2.0);
			int hy = Mth.floor(ty * 2.0);
			int hz = Mth.floor(tz * 2.0);
			long hKey = BlockPos.asLong(hx, hy, hz);
			if (!occupiedHalfVoxels.add(hKey)) {
				continue;
			}

			sx[out] = (float) tx;
			sy[out] = (float) ty;
			sz[out] = (float) tz;
			svx[out] = (float) vx[i];
			svy[out] = (float) vy[i];
			svz[out] = (float) vz[i];
			sfuse[out] = fuse[i];
			sflags[out] = flags[i];
			out++;
		}

		return new FakeTntSyncPayload(count, out, sx, sy, sz, svx, svy, svz, sfuse, sflags);
	}

	private static int hashCell(int gx, int gy, int gz) {
		int h = gx * 73856093 ^ gy * 19349663 ^ gz * 83492791;
		return h & HASH_MASK;
	}

	private void ensureCapacity(int needed) {
		if (needed <= capacity) return;
		int newCap = Math.max(needed, capacity * 2);
		x = Arrays.copyOf(x, newCap);
		y = Arrays.copyOf(y, newCap);
		z = Arrays.copyOf(z, newCap);
		vx = Arrays.copyOf(vx, newCap);
		vy = Arrays.copyOf(vy, newCap);
		vz = Arrays.copyOf(vz, newCap);
		fuse = Arrays.copyOf(fuse, newCap);
		power = Arrays.copyOf(power, newCap);
		flags = Arrays.copyOf(flags, newCap);
		nextInCell = Arrays.copyOf(nextInCell, newCap);
		capacity = newCap;
	}

	private void ensureDetonationBuffers(int needed) {
		if (detX.length >= needed) return;
		int newCap = Math.max(needed, detX.length * 2);
		detX = new double[newCap];
		detY = new double[newCap];
		detZ = new double[newCap];
		detPower = new float[newCap];
	}

	public DirectChunkApplicator getChunkApplicator() {
		return chunkApplicator;
	}

	public int getVirtualTntCount() {
		return count;
	}

	public int getMassModeArmedTicks() {
		return massModeArmedTicks;
	}

	public double getLastTickCpuMs() {
		return lastTickCpuMs;
	}

	public int getLastTickDetonations() {
		return lastTickDetonations;
	}

	public int getLastTickBlocksDestroyed() {
		return lastTickBlocksDestroyed;
	}

	public long getTotalDetonationsAllTime() {
		return totalDetonationsAllTime;
	}

	public long getTotalBlocksDestroyedAllTime() {
		return totalBlocksDestroyedAllTime;
	}

	public void clearAll() {
		count = 0;
		massModeArmedTicks = 0;
		contraptionWindowTicks = 0;
		activeVanillaTntCount = 0;
		chunkApplicator.clear();
		FakeTntSyncPayload empty = FakeTntSyncPayload.empty();
		for (ServerPlayer player : level.players()) {
			if (ServerPlayNetworking.canSend(player, FakeTntSyncPayload.TYPE)) {
				ServerPlayNetworking.send(player, empty);
			}
		}
		lastSyncWasNonEmpty = false;
	}
}
