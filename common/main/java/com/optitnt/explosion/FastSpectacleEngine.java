package com.optitnt.explosion;

import com.optitnt.OptiTntMod;
import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.network.ExplosionEffectsPayload;
import com.optitnt.tnt.VirtualTntManager;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Simplified analytical crater solver for FAST mode.
 * Uses palette-level section checks, whole-section core clears, a 6x16x16 angular
 * shadow cubemap for obsidian/bedrock/fluid protection, 4x4x4 macro-charge grouping
 * for chain TNT, and full-chunk client sync packets.
 */
public final class FastSpectacleEngine {
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();

	// 6 faces x 16x16 angular shadow cubemap (6 KB total — fits entirely in L1 CPU cache!)
	private static final int CM_RES = 16;
	private static final int CM_HALF = CM_RES / 2;
	private static final int CM_MAX = CM_RES - 1;
	private static final int CM_FACE_SIZE = CM_RES * CM_RES;
	private static final int CM_TOTAL = 6 * CM_FACE_SIZE;

	private static final Predicate<BlockState> HAS_PROTECTED_OR_BE = state ->
			state.hasBlockEntity()
					|| !state.getFluidState().isEmpty()
					|| state.getBlock().getExplosionResistance() >= 100.0F
					|| state.getBlock().defaultDestroyTime() < 0.0F
					|| (state.getBlock() instanceof TntBlock && !state.is(Blocks.TNT));

	private static final Predicate<BlockState> IS_OCCLUDER = state ->
			!state.getFluidState().isEmpty()
					|| state.getBlock().getExplosionResistance() >= 100.0F
					|| state.getBlock().defaultDestroyTime() < 0.0F;

	private static final Predicate<BlockState> IS_TNT = state -> state.is(Blocks.TNT);

	private final ServerLevel level;
	private final DirectChunkApplicator applicator;
	private final VersionCompat.ExplosionHandle spectacleExplosion;
	private int moddedTntTriggeredThisBatch = 0;

	// Reusable scratch collections (zero per-tick allocation churn)
	private final Long2ObjectOpenHashMap<MegaBlast> clusterGrid = new Long2ObjectOpenHashMap<>(256);
	private final List<MegaBlast> activeBlasts = new ArrayList<>(256);
	private final Long2ObjectOpenHashMap<LevelChunk> chunkCache = new Long2ObjectOpenHashMap<>(128);
	private final LongOpenHashSet touchedChunks = new LongOpenHashSet(128);
	private final Long2IntOpenHashMap macroTntCells = new Long2IntOpenHashMap(512);
	private final float[] shadowCubeMap = new float[CM_TOTAL];

	public FastSpectacleEngine(ServerLevel level, DirectChunkApplicator applicator) {
		this.level = level;
		this.applicator = applicator;
		this.spectacleExplosion = VersionCompat.createExplosionHandle(level);
		this.macroTntCells.defaultReturnValue(0);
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
		activeBlasts.clear();
		chunkCache.clear();
		touchedChunks.clear();
		macroTntCells.clear();
		moddedTntTriggeredThisBatch = 0;

		// 1. Aggressive Macro-Cluster Merging for massive spectacle waves
		double cellSize = Math.max(cfg.dedupClusterSize, 2.5);
		if (count > 2000) {
			cellSize = Math.max(cellSize, 10.0);
		} else if (count > 500) {
			cellSize = Math.max(cellSize, 7.0);
		} else if (count > 120) {
			cellSize = Math.max(cellSize, 4.5);
		}

		double invCell = 1.0 / cellSize;
		for (int i = 0; i < count; i++) {
			double x = detX[i];
			double y = detY[i];
			double z = detZ[i];
			float p = detPower[i];

			int gx = Mth.floor(x * invCell);
			int gy = Mth.floor(y * invCell);
			int gz = Mth.floor(z * invCell);
			long key = packGridKey(gx, gy, gz);

			MegaBlast blast = clusterGrid.get(key);
			if (blast == null) {
				blast = new MegaBlast(x, y, z, p);
				clusterGrid.put(key, blast);
				activeBlasts.add(blast);
			} else {
				blast.merge(x, y, z, p);
			}
		}

		int blastCount = activeBlasts.size();
		for (int i = 0; i < blastCount; i++) {
			activeBlasts.get(i).finalizeBlast();
		}

		// Uniform 360-degree Fisher-Yates shuffle so waves expand smoothly in every direction
		RandomSource random = level.getRandom();
		for (int i = blastCount - 1; i > 0; i--) {
			int j = random.nextInt(i + 1);
			MegaBlast tmp = activeBlasts.get(i);
			activeBlasts.set(i, activeBlasts.get(j));
			activeBlasts.set(j, tmp);
		}

		ServerChunkCache chunkSource = level.getChunkSource();
		LevelLightEngine lightEngine = chunkSource.getLightEngine();
		BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();
		int minY = VersionCompat.getMinY(level) + 1; // never touch bottom bedrock layer
		int maxY = VersionCompat.getMaxY(level) - 1;

		int totalDestroyed = 0;
		int solvedBlasts = 0;
		int solvedRaw = 0;

		double minAx = Double.POSITIVE_INFINITY, minAy = Double.POSITIVE_INFINITY, minAz = Double.POSITIVE_INFINITY;
		double maxAx = Double.NEGATIVE_INFINITY, maxAy = Double.NEGATIVE_INFINITY, maxAz = Double.NEGATIVE_INFINITY;

		for (int bi = 0; bi < blastCount; bi++) {
			if (bi >= 4 && (bi & 3) == 0 && System.nanoTime() >= deadlineNanos) {
				// Zero-loss deferral (with FLAG_DEFERRED so no ghost TNTs ever render!)
				for (int rem = bi; rem < blastCount; rem++) {
					MegaBlast d = activeBlasts.get(rem);
					virtualTnt.requeueDeferredCluster(d.x, d.y - 0.0625, d.z, d.effectiveRadius);
				}
				break;
			}

			MegaBlast b = activeBlasts.get(bi);
			solvedBlasts++;
			solvedRaw += b.mergedCount;

			double cx = b.x;
			double cy = b.y;
			double cz = b.z;
			float r = b.effectiveRadius;

			if (cx < minAx) minAx = cx;
			if (cy < minAy) minAy = cy;
			if (cz < minAz) minAz = cz;
			if (cx > maxAx) maxAx = cx;
			if (cy > maxAy) maxAy = cy;
			if (cz > maxAz) maxAz = cz;

			totalDestroyed += carveAnalyticalVolcanicSphere(
					cx, cy, cz, r,
					chunkSource, lightEngine, mutablePos,
					minY, maxY, virtualTnt, random
			);

			// Outward blast knockback to nearby flying Macro-TNTs
			virtualTnt.applyBlastImpulse(cx, cy, cz, r * 1.8, Math.min(3.2, 1.0 + b.mergedCount * 0.15));
		}

		// Spawn compressed Macro-Charges from all boundary TNT blocks hit in 4x4x4 cells
		if (!macroTntCells.isEmpty()) {
			List<MegaBlast> solvedList = solvedBlasts == blastCount ? activeBlasts : activeBlasts.subList(0, solvedBlasts);
			spawnCompressedMacroCharges(solvedList, virtualTnt, random);
		}

		// Update Heightmaps + ChunkSkyLightSources + queue ultra-compact Full-Chunk syncs!
		if (!touchedChunks.isEmpty()) {
			var it = touchedChunks.iterator();
			while (it.hasNext()) {
				long ck = it.nextLong();
				LevelChunk chunk = chunkCache.get(ck);
				if (chunk == null) continue;

				VersionCompat.markChunkUnsaved(chunk);
				// Rebuild chunk heightmaps & skyLightSources cleanly once per chunk (not per block!)
				Heightmap.primeHeightmaps(chunk, java.util.EnumSet.of(
						Heightmap.Types.WORLD_SURFACE,
						Heightmap.Types.OCEAN_FLOOR,
						Heightmap.Types.MOTION_BLOCKING,
						Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
				));
				var skySources = chunk.getSkyLightSources();
				if (skySources != null) {
					skySources.fillFrom(chunk);
				}

				applicator.enqueueFullChunkSync(ck);
				applicator.enqueueDirtyLightChunkPublic(ck);
				applicator.enqueueDirtyFluidChunkWithNeighbors(ChunkPos.getX(ck), ChunkPos.getZ(ck));
			}
		}

		// Entity knockback & spectacle audio/visuals
		if (solvedBlasts > 0 && minAx <= maxAx) {
			List<MegaBlast> solvedList = solvedBlasts == blastCount ? activeBlasts : activeBlasts.subList(0, solvedBlasts);
			applySpectacleEntityPush(solvedList, minAx, minAy, minAz, maxAx, maxAy, maxAz);
			emitSpectacleAudioVisuals(solvedList, cfg);
		}

		return new MassExplosionEngine.DetonationStats(solvedRaw, solvedBlasts, totalDestroyed);
	}

	/**
	 * Carves an organic noisy sphere directly over overlapping 16x16x16 LevelChunkSections.
	 * Uses O(1) palette pre-scan to detect occluders (obsidian, bedrock, water, lava):
	 *   - When NO occluders exist in range: pure zero-overhead analytical carving + O(1) whole-section wipe.
	 *   - When occluders exist: populates an L1-cached 6x16x16 CubeMap Shadow depth buffer in O(occluders)
	 *     and skips every shadowed block behind obsidian bunkers or water shields in O(1) per voxel!
	 */
	private int carveAnalyticalVolcanicSphere(
			double cx, double cy, double cz, float radius,
			ServerChunkCache chunkSource,
			LevelLightEngine lightEngine,
			BlockPos.MutableBlockPos mutablePos,
			int worldMinY, int worldMaxY,
			VirtualTntManager virtualTnt,
			RandomSource random
	) {
		float maxR = radius * 1.18F;
		double maxRSq = (double) maxR * (double) maxR;
		int minX = Mth.floor(cx - maxR);
		int maxX = Mth.floor(cx + maxR);
		int minY = Math.max(worldMinY, Mth.floor(cy - maxR));
		int maxY = Math.min(worldMaxY, Mth.floor(cy + maxR));
		int minZ = Mth.floor(cz - maxR);
		int maxZ = Mth.floor(cz + maxR);

		if (minY > maxY) {
			return 0;
		}

		// Vanilla underwater TNT rule: blast centered directly inside a fluid destroys 0 blocks
		int centerBx = Mth.floor(cx);
		int centerBy = Mth.floor(cy);
		int centerBz = Mth.floor(cz);
		if (centerBy >= worldMinY && centerBy <= worldMaxY) {
			long cKey = VersionCompat.packChunkPos(centerBx >> 4, centerBz >> 4);
			LevelChunk cChunk = chunkCache.get(cKey);
			if (cChunk == null) {
				cChunk = chunkSource.getChunkNow(centerBx >> 4, centerBz >> 4);
				if (cChunk != null) chunkCache.put(cKey, cChunk);
			}
			if (cChunk != null) {
				int cSecIdx = level.getSectionIndex(centerBy);
				LevelChunkSection[] cSections = cChunk.getSections();
				if (cSecIdx >= 0 && cSecIdx < cSections.length && !cSections[cSecIdx].hasOnlyAir()) {
					BlockState centerState = cSections[cSecIdx].getBlockState(centerBx & 15, centerBy & 15, centerBz & 15);
					if (!centerState.getFluidState().isEmpty()) {
						return 0;
					}
				}
			}
		}

		int minSecX = minX >> 4;
		int maxSecX = maxX >> 4;
		int minSecY = minY >> 4;
		int maxSecY = maxY >> 4;
		int minSecZ = minZ >> 4;
		int maxSecZ = maxZ >> 4;

		// Pass 1: O(1) Palette-level check for occluders -> build CubeMap Shadow ONLY if needed!
		float minOccluderDistSq = buildShadowCubeMapIfNeeded(
				cx, cy, cz, maxRSq,
				minX, maxX, minY, maxY, minZ, maxZ,
				minSecX, maxSecX, minSecY, maxSecY, minSecZ, maxSecZ,
				chunkSource
		);
		boolean hasShadow = minOccluderDistSq < Float.MAX_VALUE;

		double coreInnerR = Math.max(0.0, radius * 0.84 - 1.5);
		double coreInnerRSq = coreInnerR * coreInnerR;
		double baseRSq = (double) radius * (double) radius;

		int destroyed = 0;

		for (int secZ = minSecZ; secZ <= maxSecZ; secZ++) {
			int secBaseZ = secZ << 4;
			int lz0 = Math.max(0, minZ - secBaseZ);
			int lz1 = Math.min(15, maxZ - secBaseZ);

			for (int secX = minSecX; secX <= maxSecX; secX++) {
				long chunkKey = VersionCompat.packChunkPos(secX, secZ);
				LevelChunk chunk = chunkCache.get(chunkKey);
				if (chunk == null) {
					chunk = chunkSource.getChunkNow(secX, secZ);
					if (chunk == null) continue;
					chunkCache.put(chunkKey, chunk);
				}

				int secBaseX = secX << 4;
				int lx0 = Math.max(0, minX - secBaseX);
				int lx1 = Math.min(15, maxX - secBaseX);
				LevelChunkSection[] sections = chunk.getSections();

				for (int secY = minSecY; secY <= maxSecY; secY++) {
					int secIdx = level.getSectionIndexFromSectionY(secY);
					if (secIdx < 0 || secIdx >= sections.length) continue;

					LevelChunkSection section = sections[secIdx];
					if (section.hasOnlyAir()) continue;

					int secBaseY = secY << 4;
					int ly0 = Math.max(0, minY - secBaseY);
					int ly1 = Math.min(15, maxY - secBaseY);

					// FAST PATH: Check if all 8 corners of this 16x16x16 section lie strictly inside the inner core
					// AND closer than any occluder in the blast zone!
					double maxCornerDistSq = hasShadow
							? maxSectionCornerDistSq(secBaseX, secBaseY, secBaseZ, cx, cy, cz)
							: 0.0;
					if (coreInnerR > 8.0 && ly0 == 0 && ly1 == 15 && lx0 == 0 && lx1 == 15 && lz0 == 0 && lz1 == 15
							&& (!hasShadow || maxCornerDistSq < minOccluderDistSq)
							&& isSectionFullyInside(secBaseX, secBaseY, secBaseZ, cx, cy, cz, coreInnerRSq)) {

						// O(1) palette check: does this section have ANY bedrock/obsidian/water/BlockEntity?
						if (!section.maybeHas(HAS_PROTECTED_OR_BE)) {
							boolean hasTnt = section.maybeHas(IS_TNT);
							int wipedBlocks = wipeWholeSectionFast(section, hasTnt, secBaseX, secBaseY, secBaseZ,
									cx, cy, cz, virtualTnt, random);
							if (wipedBlocks > 0) {
								destroyed += wipedBlocks;
								touchedChunks.add(chunkKey);
								lightEngine.updateSectionStatus(SectionPos.of(secX, secY, secZ), true);
							}
							continue;
						}
					}

					// BOUNDARY / SHADOWED / PROTECTED SECTION PATH: analytical noisy sphere + O(1) CubeMap Shadow
					boolean sectionHasTnt = section.maybeHas(IS_TNT);
					boolean sectionHasProtected = section.maybeHas(HAS_PROTECTED_OR_BE);
					boolean checkShadowHere = hasShadow && maxCornerDistSq >= minOccluderDistSq;
					int secDestroyed = 0;

					for (int ly = ly0; ly <= ly1; ly++) {
						double dy = (secBaseY + ly + 0.5) - cy;
						double dySq = dy * dy;
						if (dySq > maxRSq) continue;

						for (int lz = lz0; lz <= lz1; lz++) {
							double dz = (secBaseZ + lz + 0.5) - cz;
							double dyzSq = dySq + dz * dz;
							if (dyzSq > maxRSq) continue;

							for (int lx = lx0; lx <= lx1; lx++) {
								double dx = (secBaseX + lx + 0.5) - cx;
								double distSq = dyzSq + dx * dx;

								// Organic volcanic crater jitter via fast 3D integer hash (±16%)
								int wx = secBaseX + lx;
								int wy = secBaseY + ly;
								int wz = secBaseZ + lz;
								double noiseFactor = hashNoiseFactor(wx, wy, wz);
								if (distSq > baseRSq * noiseFactor) {
									continue;
								}

								// O(1) CubeMap Shadow check: skip any block shielded behind obsidian/water/bedrock!
								if (checkShadowHere && distSq > minOccluderDistSq) {
									int cmIdx = sampleCubeMapIndex(dx, dy, dz);
									if (distSq > shadowCubeMap[cmIdx] + 0.08F) {
										continue;
									}
								}

								BlockState state = section.getBlockState(lx, ly, lz);
								if (state.isAir()) continue;

								if (sectionHasProtected) {
									if (!state.getFluidState().isEmpty()
											|| state.getBlock().getExplosionResistance() >= 100.0F
											|| state.getBlock().defaultDestroyTime() < 0.0F) {
										continue;
									}
									if (state.hasBlockEntity()) {
										mutablePos.set(wx, wy, wz);
										chunk.removeBlockEntity(mutablePos);
									}
								}

								section.setBlockState(lx, ly, lz, AIR, false);
								secDestroyed++;

								// Accumulate hit TNT into 4x4x4 volumetric macro-cells (64 blocks -> 1 Macro-Charge!)
								if (sectionHasTnt && state.is(Blocks.TNT)) {
									long cellKey = BlockPos.asLong(wx >> 2, wy >> 2, wz >> 2);
									macroTntCells.addTo(cellKey, 1);
								} else if (sectionHasProtected && state.getBlock() instanceof TntBlock && moddedTntTriggeredThisBatch < 64) {
									moddedTntTriggeredThisBatch++;
									try {
										spectacleExplosion.update(cx, cy, cz, radius);
										VersionCompat.triggerModdedTntWasExploded(
												state.getBlock(), level, new BlockPos(wx, wy, wz), spectacleExplosion.asExplosion());
									} catch (Throwable t) {
										OptiTntMod.LOGGER.debug("Modded TntBlock.wasExploded failed safely in FAST mode: {}", t.toString());
									}
								}
							}
						}
					}

					if (secDestroyed > 0) {
						destroyed += secDestroyed;
						touchedChunks.add(chunkKey);
						if (section.hasOnlyAir()) {
							lightEngine.updateSectionStatus(SectionPos.of(secX, secY, secZ), true);
						}
					}
				}
			}
		}

		return destroyed;
	}

	/**
	 * Scans ONLY sections whose palette reports obsidian/bedrock/water/lava (O(1) skip on normal sections!)
	 * and splats each occluder's angular voxel footprint into the 6x16x16 L1-cached CubeMap Shadow buffer.
	 *
	 * @return minimum squared distance to any occluder found, or Float.MAX_VALUE if none exist.
	 */
	private float buildShadowCubeMapIfNeeded(
			double cx, double cy, double cz, double maxRSq,
			int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
			int minSecX, int maxSecX, int minSecY, int maxSecY, int minSecZ, int maxSecZ,
			ServerChunkCache chunkSource
	) {
		boolean initialized = false;
		float minOccDistSq = Float.MAX_VALUE;

		for (int secZ = minSecZ; secZ <= maxSecZ; secZ++) {
			int secBaseZ = secZ << 4;
			int lz0 = Math.max(0, minZ - secBaseZ);
			int lz1 = Math.min(15, maxZ - secBaseZ);

			for (int secX = minSecX; secX <= maxSecX; secX++) {
				long chunkKey = VersionCompat.packChunkPos(secX, secZ);
				LevelChunk chunk = chunkCache.get(chunkKey);
				if (chunk == null) {
					chunk = chunkSource.getChunkNow(secX, secZ);
					if (chunk == null) continue;
					chunkCache.put(chunkKey, chunk);
				}

				int secBaseX = secX << 4;
				int lx0 = Math.max(0, minX - secBaseX);
				int lx1 = Math.min(15, maxX - secBaseX);
				LevelChunkSection[] sections = chunk.getSections();

				for (int secY = minSecY; secY <= maxSecY; secY++) {
					int secIdx = level.getSectionIndexFromSectionY(secY);
					if (secIdx < 0 || secIdx >= sections.length) continue;

					LevelChunkSection section = sections[secIdx];
					// O(1) palette skip — 99% of sections in stone/dirt/TNT worlds skip immediately!
					if (section.hasOnlyAir() || !section.maybeHas(IS_OCCLUDER)) {
						continue;
					}

					int secBaseY = secY << 4;
					int ly0 = Math.max(0, minY - secBaseY);
					int ly1 = Math.min(15, maxY - secBaseY);

					for (int ly = ly0; ly <= ly1; ly++) {
						double dy = (secBaseY + ly + 0.5) - cy;
						double dySq = dy * dy;
						if (dySq > maxRSq) continue;

						for (int lz = lz0; lz <= lz1; lz++) {
							double dz = (secBaseZ + lz + 0.5) - cz;
							double dyzSq = dySq + dz * dz;
							if (dyzSq > maxRSq) continue;

							for (int lx = lx0; lx <= lx1; lx++) {
								double dx = (secBaseX + lx + 0.5) - cx;
								double distSq = dyzSq + dx * dx;
								if (distSq > maxRSq || distSq < 0.25) continue;

								BlockState state = section.getBlockState(lx, ly, lz);
								if (state.isAir()) continue;
								if (state.getFluidState().isEmpty()
										&& state.getBlock().getExplosionResistance() < 100.0F
										&& state.getBlock().defaultDestroyTime() >= 0.0F) {
									continue;
								}

								if (!initialized) {
									Arrays.fill(shadowCubeMap, Float.MAX_VALUE);
									initialized = true;
								}
								float dSqF = (float) distSq;
								if (dSqF < minOccDistSq) {
									minOccDistSq = dSqF;
								}
								splatOccluderToCubeMap(dx, dy, dz, dSqF);
							}
						}
					}
				}
			}
		}

		return minOccDistSq;
	}

	/**
	 * Projects a 1x1x1 occluder voxel's exact angular footprint onto the CubeMap Shadow faces,
	 * sealing face-edge seams so 1-block-thick obsidian/water walls have zero shadow pinholes!
	 */
	private void splatOccluderToCubeMap(double dx, double dy, double dz, float distSq) {
		double ax = Math.abs(dx);
		double ay = Math.abs(dy);
		double az = Math.abs(dz);
		// Voxel half-extent slightly inflated (0.54) to guarantee watertight corner sealing
		final double pad = 0.54;

		if (ax > 0.25 && ax >= ay - pad && ax >= az - pad) {
			splatFace(dx > 0.0 ? 0 : 1, dz, dy, ax, pad, distSq);
		}
		if (ay > 0.25 && ay >= ax - pad && ay >= az - pad) {
			splatFace(dy > 0.0 ? 2 : 3, dx, dz, ay, pad, distSq);
		}
		if (az > 0.25 && az >= ax - pad && az >= ay - pad) {
			splatFace(dz > 0.0 ? 4 : 5, dx, dy, az, pad, distSq);
		}
	}

	private void splatFace(int face, double secU, double secV, double major, double pad, float distSq) {
		double invMajor = 1.0 / major;
		double uC = secU * invMajor;
		double vC = secV * invMajor;
		double halfSpan = pad * invMajor;

		int u0 = Math.clamp((int) Math.floor((uC - halfSpan + 1.0) * CM_HALF), 0, CM_MAX);
		int u1 = Math.clamp((int) Math.floor((uC + halfSpan + 1.0) * CM_HALF), 0, CM_MAX);
		int v0 = Math.clamp((int) Math.floor((vC - halfSpan + 1.0) * CM_HALF), 0, CM_MAX);
		int v1 = Math.clamp((int) Math.floor((vC + halfSpan + 1.0) * CM_HALF), 0, CM_MAX);

		int faceBase = face << 8; // face * 256
		for (int iv = v0; iv <= v1; iv++) {
			int rowBase = faceBase | (iv << 4);
			for (int iu = u0; iu <= u1; iu++) {
				int idx = rowBase | iu;
				if (distSq < shadowCubeMap[idx]) {
					shadowCubeMap[idx] = distSq;
				}
			}
		}
	}

	/**
	 * O(1) CubeMap angular index lookup (no trig, no sqrt — ~5ns in L1 cache).
	 */
	private static int sampleCubeMapIndex(double dx, double dy, double dz) {
		double ax = Math.abs(dx);
		double ay = Math.abs(dy);
		double az = Math.abs(dz);
		int face;
		double u, v;
		if (ax >= ay && ax >= az) {
			face = dx >= 0.0 ? 0 : 1;
			double inv = ax > 1.0E-6 ? 1.0 / ax : 0.0;
			u = dz * inv;
			v = dy * inv;
		} else if (ay >= ax && ay >= az) {
			face = dy >= 0.0 ? 2 : 3;
			double inv = ay > 1.0E-6 ? 1.0 / ay : 0.0;
			u = dx * inv;
			v = dz * inv;
		} else {
			face = dz >= 0.0 ? 4 : 5;
			double inv = az > 1.0E-6 ? 1.0 / az : 0.0;
			u = dx * inv;
			v = dy * inv;
		}
		int iu = Math.clamp((int) ((u + 1.0) * CM_HALF), 0, CM_MAX);
		int iv = Math.clamp((int) ((v + 1.0) * CM_HALF), 0, CM_MAX);
		return (face << 8) | (iv << 4) | iu;
	}

	private static double maxSectionCornerDistSq(int sx, int sy, int sz, double cx, double cy, double cz) {
		double dx = Math.max(Math.abs(cx - sx), Math.abs(cx - (sx + 16)));
		double dy = Math.max(Math.abs(cy - sy), Math.abs(cy - (sy + 16)));
		double dz = Math.max(Math.abs(cz - sz), Math.abs(cz - (sz + 16)));
		return dx * dx + dy * dy + dz * dz;
	}

	/**
	 * Wipes an entire 16x16x16 section (4,096 blocks) in ~0.015 ms.
	 * If the section contains TNT (e.g. inside a 100x100x100 TNT monolith!), collapses all TNT blocks
	 * into 4 outward-flying Mega-Charges carrying the full combined explosive energy!
	 */
	private int wipeWholeSectionFast(
			LevelChunkSection section, boolean hasTnt,
			int baseX, int baseY, int baseZ,
			double blastX, double blastY, double blastZ,
			VirtualTntManager virtualTnt, RandomSource random
	) {
		var states = section.getStates();
		int tntCount = 0;

		// Acquire PalettedContainer once for C2ME ThreadingDetector compatibility & speed
		states.acquire();
		try {
			if (hasTnt) {
				for (int ly = 0; ly < 16; ly++) {
					for (int lz = 0; lz < 16; lz++) {
						for (int lx = 0; lx < 16; lx++) {
							BlockState prev = states.getAndSetUnchecked(lx, ly, lz, AIR);
							if (prev.is(Blocks.TNT)) {
								tntCount++;
							}
						}
					}
				}
			} else {
				for (int ly = 0; ly < 16; ly++) {
					for (int lz = 0; lz < 16; lz++) {
						for (int lx = 0; lx < 16; lx++) {
							states.getAndSetUnchecked(lx, ly, lz, AIR);
						}
					}
				}
			}
		} finally {
			states.release();
		}

		section.recalcBlockCounts();

		// Collapse up to 4,096 TNT blocks in this wiped section into 4 roaring outward-flying Macro-Charges!
		if (tntCount > 0) {
			int charges = Math.min(4, Math.max(1, tntCount / 256));
			int perCharge = Math.max(1, tntCount / charges);
			float chargePower = Math.min(22.0F, 4.5F * (float) Math.pow(perCharge, 0.25));

			for (int c = 0; c < charges; c++) {
				double tx = baseX + 4.0 + (c & 1) * 8.0 + (random.nextDouble() - 0.5) * 3.0;
				double ty = baseY + 4.0 + ((c >> 1) & 1) * 8.0 + (random.nextDouble() - 0.5) * 3.0;
				double tz = baseZ + 4.0 + (((c & 1) ^ ((c >> 1) & 1)) * 8.0) + (random.nextDouble() - 0.5) * 3.0;

				double dx = tx - blastX;
				double dy = ty - blastY;
				double dz = tz - blastZ;
				double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
				double speed = 0.65 + random.nextDouble() * 0.75;
				double vx = len > 1.0E-3 ? (dx / len) * speed : (random.nextDouble() - 0.5) * 0.6;
				double vy = len > 1.0E-3 ? (dy / len) * speed + 0.25 : 0.4;
				double vz = len > 1.0E-3 ? (dz / len) * speed : (random.nextDouble() - 0.5) * 0.6;

				int shortFuse = 6 + random.nextInt(14);
				virtualTnt.spawnVirtualTnt(tx, ty, tz, vx, vy, vz, shortFuse, chargePower);
			}
		}

		return 4096;
	}

	/**
	 * Converts accumulated 4x4x4 boundary TNT cells into flying Macro-Charges so chain reactions
	 * rip organically through 1,000,000 TNT monoliths without spawning 1,000,000 entities!
	 */
	private void spawnCompressedMacroCharges(List<MegaBlast> blasts, VirtualTntManager virtualTnt, RandomSource random) {
		int blastCount = blasts.size();
		for (Long2IntMap.Entry entry : macroTntCells.long2IntEntrySet()) {
			long cellKey = entry.getLongKey();
			int tntCount = entry.getIntValue();

			double tx = (BlockPos.getX(cellKey) << 2) + 2.0 + (random.nextDouble() - 0.5) * 2.0;
			double ty = (BlockPos.getY(cellKey) << 2) + 2.0;
			double tz = (BlockPos.getZ(cellKey) << 2) + 2.0 + (random.nextDouble() - 0.5) * 2.0;

			// Push outward from nearest blast center
			double bestDistSq = Double.MAX_VALUE;
			MegaBlast nearest = null;
			int stride = Math.max(1, blastCount / 16);
			for (int i = 0; i < blastCount; i += stride) {
				MegaBlast b = blasts.get(i);
				double dx = tx - b.x;
				double dy = ty - b.y;
				double dz = tz - b.z;
				double dSq = dx * dx + dy * dy + dz * dz;
				if (dSq < bestDistSq) {
					bestDistSq = dSq;
					nearest = b;
				}
			}

			double vx = (random.nextDouble() - 0.5) * 0.25;
			double vy = 0.25 + random.nextDouble() * 0.2;
			double vz = (random.nextDouble() - 0.5) * 0.25;
			if (nearest != null && bestDistSq > 1.0E-4) {
				double dist = Math.sqrt(bestDistSq);
				double speed = 0.45 + random.nextDouble() * 0.55;
				vx += ((tx - nearest.x) / dist) * speed;
				vy += ((ty - nearest.y) / dist) * speed + 0.15;
				vz += ((tz - nearest.z) / dist) * speed;
			}

			float power = Math.min(20.0F, 4.0F * (float) Math.pow(tntCount, 0.28));
			int shortFuse = 7 + random.nextInt(15);
			virtualTnt.spawnVirtualTnt(tx, ty, tz, vx, vy, vz, shortFuse, power);
		}
	}

	private void applySpectacleEntityPush(List<MegaBlast> blasts,
	                                      double minAx, double minAy, double minAz,
	                                      double maxAx, double maxAy, double maxAz) {
		spectacleExplosion.update(
				(minAx + maxAx) * 0.5,
				(minAy + maxAy) * 0.5,
				(minAz + maxAz) * 0.5,
				8.0F
		);
		Explosion exp = spectacleExplosion.asExplosion();
		double pad = 20.0;
		AABB box = new AABB(minAx - pad, minAy - pad, minAz - pad, maxAx + pad, maxAy + pad, maxAz + pad);
		List<Entity> entities = level.getEntities((Entity) null, box,
				e -> !(e instanceof PrimedTnt) && !e.ignoreExplosion(exp));
		if (entities.isEmpty()) return;

		int step = Math.max(1, blasts.size() / 24);
		for (int ei = 0; ei < entities.size(); ei++) {
			Entity entity = entities.get(ei);
			double ex = entity.getX();
			double ey = entity.getEyeY();
			double ez = entity.getZ();
			double pushX = 0, pushY = 0, pushZ = 0;
			float maxDmg = 0;

			for (int bi = 0; bi < blasts.size(); bi += step) {
				MegaBlast b = blasts.get(bi);
				double maxDist = b.effectiveRadius * 1.8;
				double dx = ex - b.x;
				double dy = ey - b.y;
				double dz = ez - b.z;
				double dSq = dx * dx + dy * dy + dz * dz;
				if (dSq >= maxDist * maxDist || dSq < 1.0E-5) continue;
				double dist = Math.sqrt(dSq);
				double impact = (1.0 - dist / maxDist) * 0.85 * Math.min(20.0, b.mergedCount * step);
				pushX += (dx / dist) * impact;
				pushY += (dy / dist) * impact;
				pushZ += (dz / dist) * impact;
				maxDmg = Math.max(maxDmg, (float) (impact * 12.0));
			}

			if (maxDmg > 0.0F) {
				VersionCompat.hurtFromExplosion(entity, level, null, Math.min(maxDmg, 80.0F));
			}
			double pSq = pushX * pushX + pushY * pushY + pushZ * pushZ;
			if (pSq > 1.0E-4) {
				if (entity instanceof ServerPlayer sp) {
					if (sp.isSpectator() || (sp.isCreative() && sp.getAbilities().flying)) {
						continue;
					}
				}
				if (pSq > 1600.0) {
					double s = 40.0 / Math.sqrt(pSq);
					pushX *= s;
					pushY *= s;
					pushZ *= s;
				}
				VersionCompat.pushFromExplosion(entity, new Vec3(pushX, pushY, pushZ));
				if (entity instanceof ServerPlayer sp) {
					VersionCompat.sendEntityMotionPacket(sp);
				}
			}
		}
	}

	private void emitSpectacleAudioVisuals(List<MegaBlast> blasts, OptiTntConfig cfg) {
		int count = blasts.size();
		if (count == 0) return;

		int soundBudget = Math.min(cfg.maxSoundsPerTick, count);
		if (soundBudget > 0) {
			int stride = Math.max(1, count / soundBudget);
			for (int i = 0, sent = 0; i < count && sent < soundBudget; i += stride, sent++) {
				MegaBlast b = blasts.get(i);
				float pitch = (0.85F + (level.getRandom().nextFloat() - level.getRandom().nextFloat()) * 0.25F) * 0.7F;
				float volume = Math.min(8.0F, 4.5F + (float) Math.log1p(b.mergedCount) * 0.8F);
				VersionCompat.playExplosionSound(level, b.x, b.y, b.z, volume, pitch);
			}
		}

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
					MegaBlast b = blasts.get(i);
					px[out] = (float) b.x;
					py[out] = (float) b.y;
					pz[out] = (float) b.z;
					pp[out] = b.effectiveRadius;
					pm[out] = (short) Math.min(Short.MAX_VALUE, b.mergedCount);
					out++;
				}

				ExplosionEffectsPayload payload = new ExplosionEffectsPayload(out, px, py, pz, pp, pm);
				boolean anyVanillaClient = false;
				for (int i = 0; i < players.size(); i++) {
					ServerPlayer p = players.get(i);
					if (ServerPlayNetworking.canSend(p, ExplosionEffectsPayload.TYPE)) {
						ServerPlayNetworking.send(p, payload);
					} else {
						anyVanillaClient = true;
					}
				}
				if (anyVanillaClient) {
					for (int i = 0; i < Math.min(16, out); i++) {
						level.sendParticles(ParticleTypes.EXPLOSION_EMITTER, px[i], py[i] + 0.5, pz[i], 1, 1.0, 1.0, 1.0, 0.0);
					}
				}
			}
		}
	}

	/**
	 * Checks whether the farthest corner of a 16x16x16 section lies within innerRSq of (cx, cy, cz).
	 */
	private static boolean isSectionFullyInside(int sx, int sy, int sz,
	                                            double cx, double cy, double cz, double innerRSq) {
		double dx = Math.max(Math.abs(cx - sx), Math.abs(cx - (sx + 16)));
		double dy = Math.max(Math.abs(cy - sy), Math.abs(cy - (sy + 16)));
		double dz = Math.max(Math.abs(cz - sz), Math.abs(cz - (sz + 16)));
		return (dx * dx + dy * dy + dz * dz) <= innerRSq;
	}

	/**
	 * Ultra-fast deterministic 3D integer hash giving organic ±16% squared-radius noise for jagged crater walls.
	 */
	private static double hashNoiseFactor(int x, int y, int z) {
		int h = (x * 374761393) ^ (y * 668265263) ^ (z * 2147483647);
		h = (h ^ (h >>> 13)) * 1274126177;
		h ^= (h >>> 16);
		// Maps to [0.76, 1.24] squared factor (~0.87..1.11 linear radius)
		return 0.76 + ((h & 255) * (0.48 / 255.0));
	}

	private static long packGridKey(int x, int y, int z) {
		return ((long) (x & 0x1FFFFF) << 43) | ((long) (z & 0x1FFFFF) << 22) | ((long) (y & 0x3FFFFF));
	}

	private static final class MegaBlast {
		double x, y, z;
		float maxPower;
		int mergedCount;
		float effectiveRadius;

		MegaBlast(double x, double y, double z, float power) {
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
			if (power > this.maxPower) this.maxPower = power;
			this.mergedCount++;
		}

		void finalizeBlast() {
			if (mergedCount > 1) {
				double inv = 1.0 / mergedCount;
				x *= inv;
				y *= inv;
				z *= inv;
				// Dramatic volumetric spectacle radius (capped at 22 blocks so craters look colossal!)
				effectiveRadius = Math.min(22.0F, maxPower * (float) Math.pow(mergedCount, 0.25));
			} else {
				effectiveRadius = Math.min(22.0F, Math.max(4.5F, maxPower));
			}
		}
	}
}
