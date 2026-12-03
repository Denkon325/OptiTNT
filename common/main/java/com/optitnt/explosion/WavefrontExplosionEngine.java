package com.optitnt.explosion;

import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.tnt.VirtualTntManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.material.FluidState;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * ACCURATE ADVANCED ENGINE ("Точний просунутий"):
 * Multi-Source Bucketed Wavefront (26-neighbor Dial's Algorithm) replacing vanilla raycasting.
 *
 * Key advantages over raycasting:
 *   1. True Multi-Source Fusion: ALL TNTs detonating in the same region on a tick are seeded into ONE
 *      shared 3D energy grid — shockwaves merge naturally and every voxel is expanded at most ONCE!
 *   2. Realistic Shockwave Diffraction: blast pressure flows around obsidian corners and through bunker
 *      doorways while remaining 100% watertight against sealed obsidian/water shields (no diagonal leaks!).
 *   3. Zero-Allocation Dial's Buckets: O(1) push/pop in strictly decreasing energy order (no PriorityQueue,
 *      no heap sorting, lazy chunk resistance caching only on voxels actually reached by the wave).
 */
public final class WavefrontExplosionEngine {
	private static final float UNLOADED = -1.0F;
	private static final float AIR_MARKER = -2.0F;

	private static final byte FLAG_EXPANDED = 1;
	private static final byte FLAG_DESTROYED = 2;

	// Calibrated blast propagation constants (matched to vanilla stone/dirt/obsidian/water behavior)
	private static final float AIR_DECAY_PER_BLOCK = 0.72F;
	private static final float MAX_WAVE_ENERGY = 22.0F;
	private static final float BUCKET_SCALE = 16.0F; // 0.0625 energy resolution per bucket
	private static final int NUM_BUCKETS = (int) (MAX_WAVE_ENERGY * BUCKET_SCALE) + 2;
	private static final double ENERGY_NORM_P = 3.77; // matches volumetric N^0.265 law
	private static final double ENERGY_NORM_INV_P = 1.0 / ENERGY_NORM_P;

	// Max local 3D wavefront grid size per region (72^3 = 373k voxels max -> ~3 MB reusable scratch)
	private static final int MAX_REGION_AXIS = 72;
	private static final int MAX_REGION_VOXELS = 262_144; // 64x64x64

	// 26-neighbor tables: [0..5] = 6 faces, [6..17] = 12 edges, [18..25] = 8 corners
	private static final int[] OFF_X = new int[26];
	private static final int[] OFF_Y = new int[26];
	private static final int[] OFF_Z = new int[26];
	private static final float[] OFF_AIR_COST = new float[26];
	private static final float[] OFF_TRANSIT_SCALE = new float[26];
	private static final int[] OFF_FACE_MASK = new int[26];

	static {
		// 0..5: 6 face neighbors (+X, -X, +Y, -Y, +Z, -Z)
		int[][] faces = {
				{1, 0, 0}, {-1, 0, 0},
				{0, 1, 0}, {0, -1, 0},
				{0, 0, 1}, {0, 0, -1}
		};
		int idx = 0;
		for (int i = 0; i < 6; i++) {
			OFF_X[idx] = faces[i][0];
			OFF_Y[idx] = faces[i][1];
			OFF_Z[idx] = faces[i][2];
			OFF_AIR_COST[idx] = 1.0F * AIR_DECAY_PER_BLOCK;
			OFF_TRANSIT_SCALE[idx] = 1.0F;
			OFF_FACE_MASK[idx] = 1 << i;
			idx++;
		}
		// 6..17: 12 edge neighbors (distance sqrt(2))
		for (int dx = -1; dx <= 1; dx++) {
			for (int dy = -1; dy <= 1; dy++) {
				for (int dz = -1; dz <= 1; dz++) {
					int manhattan = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);
					if (manhattan == 2) {
						OFF_X[idx] = dx;
						OFF_Y[idx] = dy;
						OFF_Z[idx] = dz;
						OFF_AIR_COST[idx] = 1.4142135F * AIR_DECAY_PER_BLOCK;
						OFF_TRANSIT_SCALE[idx] = 1.12F;
						OFF_FACE_MASK[idx] = faceMaskFor(dx, dy, dz);
						idx++;
					}
				}
			}
		}
		// 18..25: 8 corner neighbors (distance sqrt(3))
		for (int dx = -1; dx <= 1; dx += 2) {
			for (int dy = -1; dy <= 1; dy += 2) {
				for (int dz = -1; dz <= 1; dz += 2) {
					OFF_X[idx] = dx;
					OFF_Y[idx] = dy;
					OFF_Z[idx] = dz;
					OFF_AIR_COST[idx] = 1.7320508F * AIR_DECAY_PER_BLOCK;
					OFF_TRANSIT_SCALE[idx] = 1.22F;
					OFF_FACE_MASK[idx] = faceMaskFor(dx, dy, dz);
					idx++;
				}
			}
		}
	}

	private static int faceMaskFor(int dx, int dy, int dz) {
		int m = 0;
		if (dx > 0) m |= (1 << 0);
		else if (dx < 0) m |= (1 << 1);
		if (dy > 0) m |= (1 << 2);
		else if (dy < 0) m |= (1 << 3);
		if (dz > 0) m |= (1 << 4);
		else if (dz < 0) m |= (1 << 5);
		return m;
	}

	private final ServerLevel level;
	private final DirectChunkApplicator applicator;
	private final MassExplosionEngine sharedEffects;

	// Reusable per-tick collections
	private final Long2ObjectOpenHashMap<MassExplosionEngine.BlastCluster> clusterGrid = new Long2ObjectOpenHashMap<>(256);
	private final List<MassExplosionEngine.BlastCluster> activeClusters = new ArrayList<>(256);
	private final List<WaveRegion> regions = new ArrayList<>(16);
	private final Long2ObjectOpenHashMap<long[]> sectionMasks = new Long2ObjectOpenHashMap<>(128);
	private final Long2ObjectOpenHashMap<LevelChunk> chunkCache = new Long2ObjectOpenHashMap<>(64);

	// Reusable flat 3D wavefront grid arrays (grown lazily, never reallocated per tick)
	private float[] bestEnergy = new float[8192];
	private float[] resCache = new float[8192];
	private byte[] voxelFlags = new byte[8192];

	// Reusable Dial's bucket priority queue (O(1) push/pop, zero heap allocations)
	private final int[] bucketHead = new int[NUM_BUCKETS];
	private int[] nodeVoxel = new int[16384];
	private int[] nodeNext = new int[16384];
	private float[] nodeEnergy = new float[16384];
	private int nodeCount = 0;

	public WavefrontExplosionEngine(ServerLevel level, DirectChunkApplicator applicator, MassExplosionEngine sharedEffects) {
		this.level = level;
		this.applicator = applicator;
		this.sharedEffects = sharedEffects;
	}

	public MassExplosionEngine.DetonationStats solveBatch(
			double[] detX, double[] detY, double[] detZ, float[] detPower, int count,
			VirtualTntManager virtualTnt,
			long deadlineNanos
	) {
		if (count <= 0) {
			return MassExplosionEngine.DetonationStats.EMPTY;
		}

		OptiTntConfig cfg = OptiTntConfig.get();
		clusterGrid.clear();
		activeClusters.clear();
		regions.clear();
		sectionMasks.clear();
		chunkCache.clear();

		// 1. Light spatial deduplication (finer than raycast because wavefront natively fuses multiple sources!)
		double baseCell = cfg.dedupClusterSize;
		double dynamicCell = baseCell;
		if (count > 8000) {
			dynamicCell = Math.max(baseCell, 4.0);
		} else if (count > 2500) {
			dynamicCell = Math.max(baseCell, 2.5);
		} else if (count > 600) {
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

			MassExplosionEngine.BlastCluster cluster = clusterGrid.get(key);
			if (cluster == null) {
				cluster = new MassExplosionEngine.BlastCluster(x, y, z, power);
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

		// Uniform 360-degree Fisher-Yates shuffle
		RandomSource random = level.getRandom();
		for (int i = clusterCount - 1; i > 0; i--) {
			int j = random.nextInt(i + 1);
			MassExplosionEngine.BlastCluster tmp = activeClusters.get(i);
			activeClusters.set(i, activeClusters.get(j));
			activeClusters.set(j, tmp);
		}

		// 2. Partition clusters into compact spatial Wavefront Regions (prevents allocating huge empty grids
		//    if two explosions happen far apart on the same tick!)
		for (int i = 0; i < clusterCount; i++) {
			MassExplosionEngine.BlastCluster c = activeClusters.get(i);
			int bx = Mth.floor(c.x);
			int by = Mth.floor(c.y);
			int bz = Mth.floor(c.z);
			int pad = Math.min(20, (int) Math.ceil((c.effectivePower * 1.15F) / AIR_DECAY_PER_BLOCK) + 2);

			WaveRegion target = null;
			for (int ri = 0; ri < regions.size(); ri++) {
				WaveRegion r = regions.get(ri);
				if (r.canInclude(bx, by, bz, pad)) {
					target = r;
					break;
				}
			}
			if (target == null) {
				target = new WaveRegion(bx, by, bz, pad);
				regions.add(target);
			} else {
				target.expand(bx, by, bz, pad);
			}
			target.clusters.add(c);
		}

		// 3. Solve each Wavefront Region in ONE multi-source Dial's wavefront pass!
		ServerChunkCache chunkSource = level.getChunkSource();
		int worldMinY = VersionCompat.getMinY(level);
		int worldMaxY = VersionCompat.getMaxY(level);

		List<MassExplosionEngine.BlastCluster> solvedList = new ArrayList<>(clusterCount);
		int solvedRawDetonations = 0;
		double minAx = Double.POSITIVE_INFINITY, minAy = Double.POSITIVE_INFINITY, minAz = Double.POSITIVE_INFINITY;
		double maxAx = Double.NEGATIVE_INFINITY, maxAy = Double.NEGATIVE_INFINITY, maxAz = Double.NEGATIVE_INFINITY;

		for (int ri = 0; ri < regions.size(); ri++) {
			if (ri > 0 && System.nanoTime() >= deadlineNanos) {
				// Zero-loss deferral of remaining regions
				for (int rem = ri; rem < regions.size(); rem++) {
					for (MassExplosionEngine.BlastCluster d : regions.get(rem).clusters) {
						virtualTnt.requeueDeferredCluster(d.x, d.y - 0.0625, d.z, d.effectivePower);
					}
				}
				break;
			}

			WaveRegion region = regions.get(ri);
			solveMultiSourceRegion(region, chunkSource, worldMinY, worldMaxY);

			for (int ci = 0; ci < region.clusters.size(); ci++) {
				MassExplosionEngine.BlastCluster c = region.clusters.get(ci);
				solvedList.add(c);
				solvedRawDetonations += c.mergedCount;

				if (c.x < minAx) minAx = c.x;
				if (c.y < minAy) minAy = c.y;
				if (c.z < minAz) minAz = c.z;
				if (c.x > maxAx) maxAx = c.x;
				if (c.y > maxAy) maxAy = c.y;
				if (c.z > maxAz) maxAz = c.z;

				// Outward blast impulse to nearby flying virtual TNTs
				virtualTnt.applyBlastImpulse(c.x, c.y, c.z, c.effectivePower * 2.0, c.knockbackMultiplier);
			}
		}

		// 4. Entity knockback/damage & audio-visuals BEFORE spawning drops (matches vanilla order)
		if (!solvedList.isEmpty() && minAx <= maxAx) {
			sharedEffects.applyEntityEffects(solvedList, minAx, minAy, minAz, maxAx, maxAy, maxAz);
			sharedEffects.emitBudgetedAudioVisuals(solvedList, cfg);
		}

		// 5. Direct chunk writes + chain-reaction TNT ignition + drops + skylight/fluid updates
		int destroyedBlocks = applicator.applySectionMasks(sectionMasks, solvedList, virtualTnt);

		return new MassExplosionEngine.DetonationStats(solvedRawDetonations, solvedList.size(), destroyedBlocks);
	}

	/**
	 * Executes ONE 26-neighbor Multi-Source Bucketed Wavefront pass across all clusters in the region.
	 * Every voxel in the blast zone is expanded at most ONCE, and shockwaves diffract naturally around
	 * obsidian walls and through bunker openings without diagonal leaking!
	 */
	private void solveMultiSourceRegion(
			WaveRegion region,
			ServerChunkCache chunkSource,
			int worldMinY, int worldMaxY
	) {
		int originX = region.minX - region.maxPad;
		int originY = Math.max(worldMinY, region.minY - region.maxPad);
		int originZ = region.minZ - region.maxPad;
		int endX = region.maxX + region.maxPad;
		int endY = Math.min(worldMaxY, region.maxY + region.maxPad);
		int endZ = region.maxZ + region.maxPad;

		int sizeX = endX - originX + 1;
		int sizeY = endY - originY + 1;
		int sizeZ = endZ - originZ + 1;
		if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
			return;
		}

		int volume = sizeX * sizeY * sizeZ;
		ensureGridCapacity(volume);

		Arrays.fill(bestEnergy, 0, volume, 0.0F);
		Arrays.fill(resCache, 0, volume, UNLOADED);
		Arrays.fill(voxelFlags, 0, volume, (byte) 0);
		Arrays.fill(bucketHead, -1);
		nodeCount = 0;

		int highestBucket = 0;
		int strideZ = sizeX;
		int strideY = sizeX * sizeZ;

		// Seed ALL clusters in this region simultaneously!
		List<MassExplosionEngine.BlastCluster> clusters = region.clusters;
		for (int i = 0; i < clusters.size(); i++) {
			MassExplosionEngine.BlastCluster c = clusters.get(i);
			int wx = Mth.floor(c.x);
			int wy = Mth.floor(c.y);
			int wz = Mth.floor(c.z);
			int lx = wx - originX;
			int ly = wy - originY;
			int lz = wz - originZ;
			if (lx < 0 || lx >= sizeX || ly < 0 || ly >= sizeY || lz < 0 || lz >= sizeZ) {
				continue;
			}

			int u = ly * strideY + lz * strideZ + lx;
			float centerRes = getResistance(u, wx, wy, wz, chunkSource);
			// Vanilla rule: TNT detonating submerged inside water/lava/obsidian destroys 0 blocks
			if (centerRes >= 100.0F) {
				continue;
			}

			float seedE = Math.min(MAX_WAVE_ENERGY, c.effectivePower * 1.15F);
			if (centerRes >= 0.0F && seedE > (centerRes + 0.3F) * 0.30F) {
				if ((voxelFlags[u] & FLAG_DESTROYED) == 0) {
					voxelFlags[u] |= FLAG_DESTROYED;
					markDestroyed(wx, wy, wz);
				}
			}

			float prevE = bestEnergy[u];
			float combinedE;
			if (prevE <= 0.0F) {
				combinedE = seedE;
			} else {
				// Associative Lp volumetric energy fusion matching N^0.265 scaling
				combinedE = (float) Math.min(MAX_WAVE_ENERGY,
						Math.pow(Math.pow(prevE, ENERGY_NORM_P) + Math.pow(seedE, ENERGY_NORM_P), ENERGY_NORM_INV_P));
			}

			if (combinedE > prevE) {
				bestEnergy[u] = combinedE;
				int b = bucketOf(combinedE);
				pushNode(b, u, combinedE);
				if (b > highestBucket) {
					highestBucket = b;
				}
			}
		}

		// Expand wavefront in strictly decreasing energy order (Dial's algorithm)
		for (int b = highestBucket; b >= 1; b--) {
			int node = bucketHead[b];
			while (node != -1) {
				int u = nodeVoxel[node];
				float poppedE = nodeEnergy[node];
				node = nodeNext[node];

				// Lazy-deletion skip: already expanded at an equal or higher energy!
				if ((voxelFlags[u] & FLAG_EXPANDED) != 0) {
					continue;
				}
				float eu = bestEnergy[u];
				if (poppedE < eu - 1.0E-4F) {
					continue;
				}
				voxelFlags[u] |= FLAG_EXPANDED;

				int ly = u / strideY;
				int rem = u - ly * strideY;
				int lz = rem / strideZ;
				int lx = rem - lz * strideZ;
				int wx = originX + lx;
				int wy = originY + ly;
				int wz = originZ + lz;

				int blockedFaces = 0;

				// Pass A: 6 face neighbors first (populates blockedFaces mask for watertight corner checks!)
				for (int n = 0; n < 6; n++) {
					int nlx = lx + OFF_X[n];
					int nly = ly + OFF_Y[n];
					int nlz = lz + OFF_Z[n];
					if (nlx < 0 || nlx >= sizeX || nly < 0 || nly >= sizeY || nlz < 0 || nlz >= sizeZ) {
						blockedFaces |= (1 << n);
						continue;
					}

					float eArrive = eu - OFF_AIR_COST[n];
					if (eArrive <= 0.06F) {
						continue;
					}

					int v = nly * strideY + nlz * strideZ + nlx;
					int nwx = wx + OFF_X[n];
					int nwy = wy + OFF_Y[n];
					int nwz = wz + OFF_Z[n];

					float res = getResistance(v, nwx, nwy, nwz, chunkSource);
					float eNext;
					if (res == AIR_MARKER) {
						eNext = eArrive;
					} else if (res >= 100.0F) {
						blockedFaces |= (1 << n);
						continue;
					} else {
						float entry = (res + 0.3F) * 0.30F;
						if (eArrive * hashJitter(nwx, nwy, nwz) > entry) {
							if ((voxelFlags[v] & FLAG_DESTROYED) == 0) {
								voxelFlags[v] |= FLAG_DESTROYED;
								markDestroyed(nwx, nwy, nwz);
							}
							eNext = eArrive - (res + 0.3F) * 0.34F;
						} else {
							blockedFaces |= (1 << n);
							continue;
						}
					}

					if (eNext > bestEnergy[v] + 0.05F) {
						bestEnergy[v] = eNext;
						int nb = bucketOf(eNext);
						if (nb >= 1) {
							pushNode(nb, v, eNext);
						}
					}
				}

				// Pass B: 12 edge + 8 corner neighbors (smooth spherical wave + zero diagonal wall leaks!)
				for (int n = 6; n < 26; n++) {
					int reqMask = OFF_FACE_MASK[n];
					if (n < 18) {
						// Edge step: block if BOTH orthogonal faces are blocked
						if ((blockedFaces & reqMask) == reqMask) {
							continue;
						}
					} else {
						// Corner step: block if >= 2 of the 3 orthogonal faces are blocked
						if (Integer.bitCount(blockedFaces & reqMask) >= 2) {
							continue;
						}
					}

					int nlx = lx + OFF_X[n];
					int nly = ly + OFF_Y[n];
					int nlz = lz + OFF_Z[n];
					if (nlx < 0 || nlx >= sizeX || nly < 0 || nly >= sizeY || nlz < 0 || nlz >= sizeZ) {
						continue;
					}

					float eArrive = eu - OFF_AIR_COST[n];
					if (eArrive <= 0.06F) {
						continue;
					}

					int v = nly * strideY + nlz * strideZ + nlx;
					if ((voxelFlags[v] & FLAG_EXPANDED) != 0) {
						continue;
					}

					int nwx = wx + OFF_X[n];
					int nwy = wy + OFF_Y[n];
					int nwz = wz + OFF_Z[n];

					float res = getResistance(v, nwx, nwy, nwz, chunkSource);
					float eNext;
					if (res == AIR_MARKER) {
						eNext = eArrive;
					} else if (res >= 100.0F) {
						continue;
					} else {
						float entry = (res + 0.3F) * 0.30F;
						if (eArrive * hashJitter(nwx, nwy, nwz) > entry) {
							if ((voxelFlags[v] & FLAG_DESTROYED) == 0) {
								voxelFlags[v] |= FLAG_DESTROYED;
								markDestroyed(nwx, nwy, nwz);
							}
							eNext = eArrive - (res + 0.3F) * 0.34F * OFF_TRANSIT_SCALE[n];
						} else {
							continue;
						}
					}

					if (eNext > bestEnergy[v] + 0.05F) {
						bestEnergy[v] = eNext;
						int nb = bucketOf(eNext);
						if (nb >= 1) {
							pushNode(nb, v, eNext);
						}
					}
				}
			}
		}
	}

	/**
	 * Lazy-loaded block/fluid explosion resistance lookup with chunk & already-destroyed caching.
	 * Returns AIR_MARKER (-2.0F) for air or already-destroyed voxels, or >= 0.0F for solid/fluid blocks.
	 */
	private float getResistance(int localIdx, int wx, int wy, int wz, ServerChunkCache chunkSource) {
		float cached = resCache[localIdx];
		if (cached != UNLOADED) {
			return cached;
		}

		int cx = wx >> 4;
		int cy = wy >> 4;
		int cz = wz >> 4;
		long secKey = SectionPos.asLong(cx, cy, cz);
		long[] mask = sectionMasks.get(secKey);
		if (mask != null) {
			int bitIdx = ((wy & 15) << 8) | ((wz & 15) << 4) | (wx & 15);
			if ((mask[bitIdx >> 6] & (1L << (bitIdx & 63))) != 0L) {
				resCache[localIdx] = AIR_MARKER;
				return AIR_MARKER;
			}
		}

		long chunkKey = VersionCompat.packChunkPos(cx, cz);
		LevelChunk chunk = chunkCache.get(chunkKey);
		if (chunk == null) {
			chunk = chunkSource.getChunkNow(cx, cz);
			if (chunk == null) {
				// Treat unloaded chunks as impassable barrier
				resCache[localIdx] = 3600000.0F;
				return 3600000.0F;
			}
			chunkCache.put(chunkKey, chunk);
		}

		int secIdx = level.getSectionIndexFromSectionY(cy);
		LevelChunkSection[] sections = chunk.getSections();
		if (secIdx < 0 || secIdx >= sections.length) {
			resCache[localIdx] = AIR_MARKER;
			return AIR_MARKER;
		}

		LevelChunkSection section = sections[secIdx];
		if (section.hasOnlyAir()) {
			resCache[localIdx] = AIR_MARKER;
			return AIR_MARKER;
		}

		BlockState state = section.getBlockState(wx & 15, wy & 15, wz & 15);
		if (state.isAir()) {
			resCache[localIdx] = AIR_MARKER;
			return AIR_MARKER;
		}

		float res = state.getBlock().getExplosionResistance();
		if (state.getBlock().defaultDestroyTime() < 0.0F) {
			res = 3600000.0F;
		}
		FluidState fluid = state.getFluidState();
		if (!fluid.isEmpty()) {
			res = Math.max(res, fluid.getExplosionResistance());
		}
		resCache[localIdx] = res;
		return res;
	}

	private void markDestroyed(int wx, int wy, int wz) {
		long secKey = SectionPos.asLong(wx >> 4, wy >> 4, wz >> 4);
		long[] mask = sectionMasks.get(secKey);
		if (mask == null) {
			mask = new long[64];
			sectionMasks.put(secKey, mask);
		}
		int bitIdx = ((wy & 15) << 8) | ((wz & 15) << 4) | (wx & 15);
		mask[bitIdx >> 6] |= (1L << (bitIdx & 63));
	}

	private static int bucketOf(float energy) {
		if (energy <= 0.0F) return 0;
		int b = (int) (energy * BUCKET_SCALE);
		return Math.min(b, NUM_BUCKETS - 1);
	}

	private void pushNode(int bucket, int voxel, float energy) {
		if (nodeCount >= nodeVoxel.length) {
			int newCap = nodeVoxel.length * 2;
			nodeVoxel = Arrays.copyOf(nodeVoxel, newCap);
			nodeNext = Arrays.copyOf(nodeNext, newCap);
			nodeEnergy = Arrays.copyOf(nodeEnergy, newCap);
		}
		int idx = nodeCount++;
		nodeVoxel[idx] = voxel;
		nodeEnergy[idx] = energy;
		nodeNext[idx] = bucketHead[bucket];
		bucketHead[bucket] = idx;
	}

	private void ensureGridCapacity(int needed) {
		if (bestEnergy.length >= needed) return;
		int newCap = Math.max(needed, bestEnergy.length * 2);
		bestEnergy = new float[newCap];
		resCache = new float[newCap];
		voxelFlags = new byte[newCap];
	}

	/**
	 * Deterministic 3D rocky crater jitter in [0.82, 1.18] for natural jagged walls without Random overhead.
	 */
	private static float hashJitter(int x, int y, int z) {
		int h = (x * 374761393) ^ (y * 668265263) ^ (z * 2147483647);
		h = (h ^ (h >>> 13)) * 1274126177;
		h ^= (h >>> 16);
		return 0.82F + ((h & 255) * (0.36F / 255.0F));
	}

	private static long packGridKey(int x, int y, int z) {
		return ((long) (x & 0x1FFFFF) << 43) | ((long) (z & 0x1FFFFF) << 22) | ((long) (y & 0x3FFFFF));
	}

	private static final class WaveRegion {
		int minX, maxX, minY, maxY, minZ, maxZ;
		int maxPad;
		final List<MassExplosionEngine.BlastCluster> clusters = new ArrayList<>(16);

		WaveRegion(int x, int y, int z, int pad) {
			this.minX = this.maxX = x;
			this.minY = this.maxY = y;
			this.minZ = this.maxZ = z;
			this.maxPad = pad;
		}

		boolean canInclude(int x, int y, int z, int pad) {
			int nMinX = Math.min(minX, x);
			int nMaxX = Math.max(maxX, x);
			int nMinY = Math.min(minY, y);
			int nMaxY = Math.max(maxY, y);
			int nMinZ = Math.min(minZ, z);
			int nMaxZ = Math.max(maxZ, z);
			int nPad = Math.max(maxPad, pad);

			long sx = (long) (nMaxX - nMinX) + 2L * nPad + 1L;
			long sy = (long) (nMaxY - nMinY) + 2L * nPad + 1L;
			long sz = (long) (nMaxZ - nMinZ) + 2L * nPad + 1L;
			return sx <= MAX_REGION_AXIS && sy <= MAX_REGION_AXIS && sz <= MAX_REGION_AXIS
					&& (sx * sy * sz) <= MAX_REGION_VOXELS;
		}

		void expand(int x, int y, int z, int pad) {
			if (x < minX) minX = x;
			if (x > maxX) maxX = x;
			if (y < minY) minY = y;
			if (y > maxY) maxY = y;
			if (z < minZ) minZ = z;
			if (z > maxZ) maxZ = z;
			if (pad > maxPad) maxPad = pad;
		}
	}
}
