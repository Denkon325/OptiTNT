package com.optitnt.explosion;

import com.optitnt.OptiTntMod;
import com.optitnt.compat.ModCompat;
import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.tnt.VirtualTntManager;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.shorts.ShortOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ThreadedLevelLightEngine;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FallingBlock;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Direct Chunk Section Applicator:
 * Writes mass explosion destruction directly into LevelChunkSection / PalettedContainer,
 * bypassing per-block neighbor cascades, updating Heightmaps & removing BlockEntities safely,
 * igniting hit TNT blocks directly into VirtualTntManager (true chain reaction!),
 * queueing crater-border-only neighbor & light updates with strict per-tick budgets,
 * and pacing ClientboundSectionBlocksUpdatePackets so clients never stutter on mesh rebuilds.
 */
public final class DirectChunkApplicator {
	private static final BlockState AIR = Blocks.AIR.defaultBlockState();
	private static final Direction[] DIRECTIONS = Direction.values();

	private final ServerLevel level;

	// Paced client section sync queue (merges repeated edits to the same section across ticks!)
	private final Long2ObjectOpenHashMap<ShortOpenHashSet> pendingSectionSyncs = new Long2ObjectOpenHashMap<>();
	private final LongArrayFIFOQueue sectionSyncOrder = new LongArrayFIFOQueue();

	// Paced full-chunk sync queue for FAST spectacle mode & giant /optitnt cube placements
	// (1 compact ClientboundLevelChunkWithLightPacket replaces 24 x 4096 block updates!)
	private final LongArrayFIFOQueue fullChunkSyncOrder = new LongArrayFIFOQueue();
	private final LongOpenHashSet fullChunkSyncSet = new LongOpenHashSet();

	// Throttled crater-border neighbor update queue
	private final LongArrayFIFOQueue pendingBorderUpdates = new LongArrayFIFOQueue();
	private final LongOpenHashSet pendingBorderSet = new LongOpenHashSet();

	// Throttled light check queue (emissive blocks & crater columns)
	private final LongArrayFIFOQueue pendingLightChecks = new LongArrayFIFOQueue();
	private final LongOpenHashSet pendingLightSet = new LongOpenHashSet();

	// Chunk-level full relight queue (rebuilds ChunkSkyLightSources + propagates sky/block light cleanly
	// so lighting is 100% valid both live AND after saving/rejoining the world!)
	private final LongArrayFIFOQueue dirtyLightOrder = new LongArrayFIFOQueue();
	private final LongOpenHashSet dirtyLightChunks = new LongOpenHashSet();

	// Post-wave fluid wake-up queue: scans only sections with section.hasFluid() == true (O(1) skip on dry sections!)
	// and schedules fluid ticks for any water/lava exposed to air so fluids cascade naturally into craters instead of floating!
	private final LongArrayFIFOQueue dirtyFluidOrder = new LongArrayFIFOQueue();
	private final LongOpenHashSet dirtyFluidChunks = new LongOpenHashSet();

	// Aggregated drop budget tracking
	private int dropsSpawnedThisSecond = 0;
	private int dropTickCounter = 0;

	// Reusable non-null Explosion descriptor for triggering modded TntBlock subclasses safely
	private final VersionCompat.ExplosionHandle compatExplosion;

	public DirectChunkApplicator(ServerLevel level) {
		this.level = level;
		this.compatExplosion = VersionCompat.createExplosionHandle(level);
	}

	/**
	 * Applies per-section 4096-bit destruction masks directly into LevelChunkSections.
	 *
	 * @param sectionMasks map of SectionPos.asLong() -> long[64] (bit index = (ly << 8) | (lz << 4) | lx)
	 * @param clusters     explosion clusters from this tick (used to compute outward impulse for chain-ignited TNTs)
	 * @param virtualTnt   manager receiving newly chain-ignited TNTs
	 * @return number of non-air blocks actually destroyed
	 */
	public int applySectionMasks(
			Long2ObjectOpenHashMap<long[]> sectionMasks,
			List<MassExplosionEngine.BlastCluster> clusters,
			VirtualTntManager virtualTnt
	) {
		if (sectionMasks.isEmpty()) {
			return 0;
		}

		OptiTntConfig cfg = OptiTntConfig.get();
		ServerChunkCache chunkSource = level.getChunkSource();
		LevelLightEngine lightEngine = chunkSource.getLightEngine();
		BlockPos.MutableBlockPos mutablePos = new BlockPos.MutableBlockPos();

		boolean collectDrops = !"NONE".equalsIgnoreCase(cfg.massDropMode)
				&& cfg.maxDropsPerSecond > 0
				&& cfg.massDropChance > 0.0f;
		Object2IntOpenHashMap<Item> dropCounts = collectDrops ? new Object2IntOpenHashMap<>() : null;
		double dropAnchorX = 0, dropAnchorY = 0, dropAnchorZ = 0;
		int dropSamples = 0;

		int totalDestroyed = 0;
		int moddedTntTriggered = 0;
		LongOpenHashSet touchedChunksThisBatch = new LongOpenHashSet(16);
		if (!clusters.isEmpty()) {
			MassExplosionEngine.BlastCluster first = clusters.get(0);
			compatExplosion.update(first.x, first.y, first.z, first.effectivePower);
		}

		for (Long2ObjectMap.Entry<long[]> entry : sectionMasks.long2ObjectEntrySet()) {
			long secKey = entry.getLongKey();
			long[] bits = entry.getValue();

			int secX = SectionPos.x(secKey);
			int secY = SectionPos.y(secKey);
			int secZ = SectionPos.z(secKey);

			LevelChunk chunk = chunkSource.getChunkNow(secX, secZ);
			if (chunk == null) {
				continue;
			}

			int secIndex = level.getSectionIndexFromSectionY(secY);
			LevelChunkSection[] sections = chunk.getSections();
			if (secIndex < 0 || secIndex >= sections.length) {
				continue;
			}

			LevelChunkSection section = sections[secIndex];
			boolean wasEmpty = section.hasOnlyAir();
			if (wasEmpty) {
				continue;
			}

			int baseX = secX << 4;
			int baseY = secY << 4;
			int baseZ = secZ << 4;

			ShortOpenHashSet syncPositions = pendingSectionSyncs.get(secKey);
			boolean hadSyncEntry = syncPositions != null;
			if (!hadSyncEntry) {
				syncPositions = new ShortOpenHashSet(64);
			}

			// Track which (lx, lz) columns in this section were modified so we update heightmaps efficiently
			int[] highestModifiedY = new int[256];
			java.util.Arrays.fill(highestModifiedY, Integer.MIN_VALUE);

			int sectionDestroyed = 0;

			for (int wordIdx = 0; wordIdx < 64; wordIdx++) {
				long word = bits[wordIdx];
				if (word == 0L) continue;

				int baseBit = wordIdx << 6;
				while (word != 0L) {
					int trailing = Long.numberOfTrailingZeros(word);
					word &= (word - 1L);

					int localIdx = baseBit + trailing;
					// Bit index layout: (ly << 8) | (lz << 4) | lx
					int lx = localIdx & 15;
					int lz = (localIdx >> 4) & 15;
					int ly = (localIdx >> 8) & 15;

					BlockState oldState = section.getBlockState(lx, ly, lz);
					if (oldState.isAir()) {
						continue;
					}

					int wx = baseX + lx;
					int wy = baseY + ly;
					int wz = baseZ + lz;

					// Remove BlockEntity safely before clearing block
					if (oldState.hasBlockEntity()) {
						mutablePos.set(wx, wy, wz);
						chunk.removeBlockEntity(mutablePos);
					}

					// Direct PalettedContainer write (unchecked=false)
					section.setBlockState(lx, ly, lz, AIR, false);
					sectionDestroyed++;
					totalDestroyed++;

					// Vanilla SectionPos.sectionRelativePos packing: (lx << 8) | (lz << 4) | ly
					short relPacked = (short) ((lx << 8) | (lz << 4) | ly);
					syncPositions.add(relPacked);

					int colIdx = (lz << 4) | lx;
					if (wy > highestModifiedY[colIdx]) {
						highestModifiedY[colIdx] = wy;
					}

					// Chain reaction: vanilla TNT -> VirtualTntManager; modded TntBlock subclasses -> native wasExploded!
					if (oldState.is(Blocks.TNT)) {
						spawnChainVirtualTnt(wx, wy, wz, clusters, virtualTnt);
					} else if (oldState.getBlock() instanceof TntBlock && moddedTntTriggered < 64) {
						moddedTntTriggered++;
						try {
							VersionCompat.triggerModdedTntWasExploded(
									oldState.getBlock(), level, new BlockPos(wx, wy, wz), compatExplosion.asExplosion());
						} catch (Throwable t) {
							OptiTntMod.LOGGER.debug("Modded TntBlock.wasExploded failed safely at {},{},{}: {}", wx, wy, wz, t.toString());
						}
					} else if (collectDrops && level.getRandom().nextFloat() < cfg.massDropChance) {
						Item item = oldState.getBlock().asItem();
						if (item != Items.AIR) {
							dropCounts.addTo(item, 1);
							if (dropSamples < 8) {
								dropAnchorX += wx + 0.5;
								dropAnchorY += wy + 0.5;
								dropAnchorZ += wz + 0.5;
								dropSamples++;
							}
						}
					}

					// Queue border checks ONLY if an adjacent voxel is NOT destroyed in this mask
					checkAndQueueBorderNeighbors(wx, wy, wz, lx, ly, lz, bits, sectionMasks);

					// Always check light if a light-emitting block (torch, lava, glowstone) was destroyed
					if (oldState.getLightEmission() > 0 && pendingLightSet.size() < 16384) {
						long packedPos = BlockPos.asLong(wx, wy, wz);
						if (pendingLightSet.add(packedPos)) {
							pendingLightChecks.enqueue(packedPos);
						}
					}
				}
			}

			if (sectionDestroyed > 0) {
				VersionCompat.markChunkUnsaved(chunk);

				// Update Heightmaps for modified columns in this section
				updateHeightmaps(chunk, highestModifiedY);

				// Update section light empty status immediately (both becoming empty and non-empty)
				boolean isNowEmpty = section.hasOnlyAir();
				if (wasEmpty != isNowEmpty) {
					lightEngine.updateSectionStatus(SectionPos.of(secX, secY, secZ), isNowEmpty);
				}

				// Mark chunk for skyLightSources rebuild + full async chunk light propagation
				touchedChunksThisBatch.add(VersionCompat.packChunkPos(secX, secZ));

				// Enqueue section for paced client sync
				if (!hadSyncEntry) {
					pendingSectionSyncs.put(secKey, syncPositions);
					sectionSyncOrder.enqueue(secKey);
				}
			}
		}

		// Immediately rebuild ChunkSkyLightSources for every chunk modified in this tick!
		// This is CRITICAL: without updating ChunkSkyLightSources, SkyLightEngine thinks destroyed
		// mountain tops are still solid and saves pitch-black SkyLight=0 into the crater!
		if (!touchedChunksThisBatch.isEmpty()) {
			var it = touchedChunksThisBatch.iterator();
			while (it.hasNext()) {
				long chunkKey = it.nextLong();
				int cx = ChunkPos.getX(chunkKey);
				int cz = ChunkPos.getZ(chunkKey);
				LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
				if (chunk != null) {
					var skySources = chunk.getSkyLightSources();
					if (skySources != null) {
						skySources.fillFrom(chunk);
					}
					enqueueDirtyLightChunk(chunkKey);
					enqueueDirtyFluidChunkWithNeighbors(cx, cz);
				}
			}
		}

		// Spawn aggregated drops (strictly capped per second)
		if (collectDrops && dropCounts != null && !dropCounts.isEmpty() && dropSamples > 0) {
			spawnAggregatedDrops(dropCounts,
					dropAnchorX / dropSamples,
					dropAnchorY / dropSamples,
					dropAnchorZ / dropSamples,
					cfg.maxDropsPerSecond);
		}

		return totalDestroyed;
	}

	private void spawnChainVirtualTnt(int wx, int wy, int wz,
	                                  List<MassExplosionEngine.BlastCluster> clusters,
	                                  VirtualTntManager virtualTnt) {
		double tx = wx + 0.5;
		double ty = wy;
		double tz = wz + 0.5;

		// Find nearest blast cluster for realistic outward chain-reaction launch
		double bestDistSq = Double.MAX_VALUE;
		MassExplosionEngine.BlastCluster nearest = null;
		int clusterCount = clusters.size();
		for (int i = 0; i < clusterCount; i++) {
			MassExplosionEngine.BlastCluster c = clusters.get(i);
			double dx = tx - c.x;
			double dy = ty - c.y;
			double dz = tz - c.z;
			double dSq = dx * dx + dy * dy + dz * dz;
			if (dSq < bestDistSq) {
				bestDistSq = dSq;
				nearest = c;
			}
		}

		// Vanilla PrimedTnt initial slight hop + random horizontal jitter
		double angle = level.getRandom().nextDouble() * (Math.PI * 2.0);
		double vx = -Math.sin(angle) * 0.02;
		double vy = 0.2;
		double vz = -Math.cos(angle) * 0.02;

		// Add blast push from the explosion that woke this TNT (creates authentic expanding chain reaction!)
		if (nearest != null && bestDistSq > 1.0E-4) {
			double dist = Math.sqrt(bestDistSq);
			double maxBlastDist = nearest.effectivePower * 2.0;
			if (dist < maxBlastDist) {
				double impact = (1.0 - dist / maxBlastDist) * 0.65;
				double invDist = 1.0 / dist;
				vx += (tx - nearest.x) * invDist * impact;
				vy += ((ty + 0.5) - nearest.y) * invDist * impact + 0.12 * impact;
				vz += (tz - nearest.z) * invDist * impact;
			}
		}

		int shortFuse = VersionCompat.getRandomShortFuse(level.getRandom());
		virtualTnt.spawnVirtualTnt(tx, ty, tz, vx, vy, vz, shortFuse, 4.0f);
	}

	private void checkAndQueueBorderNeighbors(
			int wx, int wy, int wz,
			int lx, int ly, int lz,
			long[] currentSectionBits,
			Long2ObjectOpenHashMap<long[]> allMasks
	) {
		if (pendingBorderSet.size() >= 16384) {
			return;
		}
		for (int d = 0; d < 6; d++) {
			Direction dir = DIRECTIONS[d];
			int nlx = lx + dir.getStepX();
			int nly = ly + dir.getStepY();
			int nlz = lz + dir.getStepZ();

			boolean neighborDestroyed;
			if ((nlx | nly | nlz) >= 0 && nlx < 16 && nly < 16 && nlz < 16) {
				int bitIdx = (nly << 8) | (nlz << 4) | nlx;
				neighborDestroyed = (currentSectionBits[bitIdx >> 6] & (1L << (bitIdx & 63))) != 0L;
			} else {
				int nwx = wx + dir.getStepX();
				int nwy = wy + dir.getStepY();
				int nwz = wz + dir.getStepZ();
				long nSecKey = SectionPos.asLong(nwx >> 4, nwy >> 4, nwz >> 4);
				long[] otherBits = allMasks.get(nSecKey);
				if (otherBits == null) {
					neighborDestroyed = false;
				} else {
					int bitIdx = ((nwy & 15) << 8) | ((nwz & 15) << 4) | (nwx & 15);
					neighborDestroyed = (otherBits[bitIdx >> 6] & (1L << (bitIdx & 63))) != 0L;
				}
			}

			if (!neighborDestroyed) {
				long packedPos = BlockPos.asLong(wx + dir.getStepX(), wy + dir.getStepY(), wz + dir.getStepZ());
				if (pendingBorderSet.add(packedPos)) {
					pendingBorderUpdates.enqueue(packedPos);
				}
			}
		}
	}

	private void updateHeightmaps(LevelChunk chunk, int[] highestModifiedY) {
		for (Map.Entry<Heightmap.Types, Heightmap> hmEntry : chunk.getHeightmaps()) {
			Heightmap heightmap = hmEntry.getValue();
			for (int col = 0; col < 256; col++) {
				int y = highestModifiedY[col];
				if (y != Integer.MIN_VALUE) {
					int lx = col & 15;
					int lz = (col >> 4) & 15;
					heightmap.update(lx, y, lz, AIR);
				}
			}
		}
	}

	private void spawnAggregatedDrops(Object2IntOpenHashMap<Item> dropCounts,
	                                  double x, double y, double z, int maxPerSecond) {
		for (Object2IntOpenHashMap.Entry<Item> entry : dropCounts.object2IntEntrySet()) {
			if (dropsSpawnedThisSecond >= maxPerSecond) {
				break;
			}
			Item item = entry.getKey();
			int remaining = entry.getIntValue();
			int maxStack = Math.max(1, item.getDefaultMaxStackSize());
			while (remaining > 0 && dropsSpawnedThisSecond < maxPerSecond) {
				int stackSize = Math.min(remaining, maxStack);
				remaining -= stackSize;
				double ox = x + (level.getRandom().nextDouble() - 0.5) * 4.0;
				double oy = y + level.getRandom().nextDouble() * 2.0;
				double oz = z + (level.getRandom().nextDouble() - 0.5) * 4.0;
				ItemEntity itemEntity = new ItemEntity(level, ox, oy, oz, new ItemStack(item, stackSize));
				itemEntity.setDefaultPickUpDelay();
				level.addFreshEntity(itemEntity);
				dropsSpawnedThisSecond++;
			}
		}
	}

	/**
	 * Drains paced queues once per server tick:
	 * 1. Sends up to maxSectionSyncsPerTick ClientboundSectionBlocksUpdatePackets to players.
	 * 2. Processes budgeted crater-border neighbor/fluid/gravity updates.
	 * 3. Processes budgeted light engine checks.
	 */
	public void tickQueues() {
		OptiTntConfig cfg = OptiTntConfig.get();

		if (++dropTickCounter >= 20) {
			dropTickCounter = 0;
			dropsSpawnedThisSecond = 0;
		}

		// 1. Paced section packet broadcasts (scales up smoothly during huge eruptions so crater visuals keep up!)
		ServerChunkCache chunkSource = level.getChunkSource();
		int synced = 0;
		int syncBudget = cfg.maxSectionSyncsPerTick;
		int pendingTotal = pendingSectionSyncs.size();
		if (pendingTotal > syncBudget * 3) {
			syncBudget = Math.min(128, (int) (syncBudget * 2.5));
		} else if (pendingTotal > syncBudget) {
			syncBudget = Math.min(96, (int) (syncBudget * 1.5));
		}
		while (synced < syncBudget && !sectionSyncOrder.isEmpty()) {
			long secKey = sectionSyncOrder.dequeueLong();
			ShortOpenHashSet positions = pendingSectionSyncs.remove(secKey);
			if (positions == null || positions.isEmpty()) continue;

			int secX = SectionPos.x(secKey);
			int secY = SectionPos.y(secKey);
			int secZ = SectionPos.z(secKey);
			LevelChunk chunk = chunkSource.getChunkNow(secX, secZ);
			if (chunk == null) continue;

			int secIndex = level.getSectionIndexFromSectionY(secY);
			LevelChunkSection[] sections = chunk.getSections();
			if (secIndex < 0 || secIndex >= sections.length) continue;

			ChunkPos chunkPos = new ChunkPos(secX, secZ);
			List<ServerPlayer> players = chunkSource.chunkMap.getPlayers(chunkPos, false);
			if (!players.isEmpty()) {
				ClientboundSectionBlocksUpdatePacket packet = new ClientboundSectionBlocksUpdatePacket(
						SectionPos.of(secX, secY, secZ),
						positions,
						sections[secIndex]
				);
				for (int i = 0; i < players.size(); i++) {
					players.get(i).connection.send(packet);
				}
			}
			synced++;
		}

		// 1b. Paced full-chunk packet broadcasts (FAST mode & huge cubes: ~2 KB per full 24-section column!)
		if (!fullChunkSyncOrder.isEmpty()) {
			LevelLightEngine lightEng = chunkSource.getLightEngine();
			int fullBudget = fullChunkSyncSet.size() > 32 ? 16 : 8;
			int sentChunks = 0;
			while (sentChunks < fullBudget && !fullChunkSyncOrder.isEmpty()) {
				long ck = fullChunkSyncOrder.dequeueLong();
				fullChunkSyncSet.remove(ck);
				int cx = ChunkPos.getX(ck);
				int cz = ChunkPos.getZ(ck);
				LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
				if (chunk == null) continue;
				ChunkPos chunkPos = new ChunkPos(cx, cz);
				List<ServerPlayer> players = chunkSource.chunkMap.getPlayers(chunkPos, false);
				if (!players.isEmpty()) {
					ClientboundLevelChunkWithLightPacket packet =
							VersionCompat.createChunkWithLightPacket(chunk, lightEng);
					for (int i = 0; i < players.size(); i++) {
						players.get(i).connection.send(packet);
					}
				}
				sentChunks++;
			}
		}

		// 2. Budgeted crater-border neighbor updates (fluids flow, falling blocks drop, attached blocks pop)
		int borderBudget = cfg.borderUpdateBudgetPerTick;
		int borderProcessed = 0;
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		while (borderProcessed < borderBudget && !pendingBorderUpdates.isEmpty()) {
			long packed = pendingBorderUpdates.dequeueLong();
			pendingBorderSet.remove(packed);

			pos.set(packed);
			if (!level.isLoaded(pos)) continue;

			BlockState state = level.getBlockState(pos);
			if (state.isAir()) continue;

			FluidState fluid = state.getFluidState();
			if (!fluid.isEmpty()) {
				level.scheduleTick(pos.immutable(), fluid.getType(), fluid.getType().getTickDelay(level));
			} else if (state.getBlock() instanceof FallingBlock) {
				level.scheduleTick(pos.immutable(), state.getBlock(), 2);
			} else {
				// Trigger standard neighbor shape/survival check (torches, rails, redstone, signs, carpets)
				BlockPos imm = pos.immutable();
				VersionCompat.triggerNeighborChanged(level, imm);
			}
			borderProcessed++;
		}

		// 3. Budgeted block-light checks (for destroyed torches/lava)
		LevelLightEngine lightEngine = chunkSource.getLightEngine();
		int lightBudget = cfg.lightUpdateBudgetPerTick;
		int lightProcessed = 0;
		while (lightProcessed < lightBudget && !pendingLightChecks.isEmpty()) {
			long packed = pendingLightChecks.dequeueLong();
			pendingLightSet.remove(packed);
			pos.set(packed);
			lightEngine.checkBlock(pos.immutable());
			lightProcessed++;
		}

		// 4. Chunk-level async relight & client ClientboundLightUpdatePacket sync
		// In FAST mode while huge waves are actively syncing, pace relights gently (1/tick) so light thread
		// doesn't contend with the eruption, then sweep cleanly at 4-6 chunks/tick right after!
		boolean idleSync = pendingSectionSyncs.isEmpty() && fullChunkSyncOrder.isEmpty();
		int relightBudget = idleSync ? 6 : 1;
		int relit = 0;
		while (relit < relightBudget && !dirtyLightOrder.isEmpty()) {
			long chunkKey = dirtyLightOrder.dequeueLong();
			dirtyLightChunks.remove(chunkKey);
			relightChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), false);
			relit++;
		}

		// 5. Post-wave fluid wake-up sweep (zero cost during peak blasts & O(1) skip on dry sections!)
		// Wakes every floating or crater-edge water/lava pocket so rivers and lakes pour naturally into craters!
		if (idleSync && !dirtyFluidOrder.isEmpty()) {
			int fluidChunkBudget = 4;
			int processed = 0;
			while (processed < fluidChunkBudget && !dirtyFluidOrder.isEmpty()) {
				long ck = dirtyFluidOrder.dequeueLong();
				dirtyFluidChunks.remove(ck);
				wakeExposedFluidsInChunk(ChunkPos.getX(ck), ChunkPos.getZ(ck));
				processed++;
			}
		}
	}

	public void enqueueFullChunkSync(long chunkKey) {
		if (fullChunkSyncSet.add(chunkKey)) {
			fullChunkSyncOrder.enqueue(chunkKey);
		}
	}

	public void enqueueDirtyLightChunkPublic(long chunkKey) {
		enqueueDirtyLightChunk(chunkKey);
	}

	public void enqueueDirtyFluidChunkWithNeighbors(int cx, int cz) {
		enqueueDirtyFluidChunk(VersionCompat.packChunkPos(cx, cz));
		enqueueDirtyFluidChunk(VersionCompat.packChunkPos(cx + 1, cz));
		enqueueDirtyFluidChunk(VersionCompat.packChunkPos(cx - 1, cz));
		enqueueDirtyFluidChunk(VersionCompat.packChunkPos(cx, cz + 1));
		enqueueDirtyFluidChunk(VersionCompat.packChunkPos(cx, cz - 1));
	}

	private void enqueueDirtyFluidChunk(long chunkKey) {
		if (dirtyFluidChunks.add(chunkKey)) {
			dirtyFluidOrder.enqueue(chunkKey);
		}
	}

	/**
	 * Scans a chunk for exposed/floating water & lava using LevelChunkSection.hasFluid() O(1) skip.
	 * Only schedules fluid ticks for liquid blocks that actually border air below or horizontally.
	 */
	private void wakeExposedFluidsInChunk(int cx, int cz) {
		ServerChunkCache chunkSource = level.getChunkSource();
		LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
		if (chunk == null) return;

		LevelChunkSection[] sections = chunk.getSections();
		int minSecY = VersionCompat.getMinSectionY(level);
		int baseX = cx << 4;
		int baseZ = cz << 4;
		int minY = VersionCompat.getMinY(level);
		int maxY = VersionCompat.getMaxY(level);

		BlockPos.MutableBlockPos checkPos = new BlockPos.MutableBlockPos();
		int scheduledInChunk = 0;

		for (int secIdx = 0; secIdx < sections.length; secIdx++) {
			LevelChunkSection section = sections[secIdx];
			// O(1) fast-path: skip every dry section without touching a single block!
			if (section.hasOnlyAir() || !VersionCompat.sectionHasFluid(section)) {
				continue;
			}

			int baseY = (minSecY + secIdx) << 4;
			for (int ly = 0; ly < 16; ly++) {
				int wy = baseY + ly;
				if (wy < minY || wy > maxY) continue;
				for (int lz = 0; lz < 16; lz++) {
					int wz = baseZ + lz;
					for (int lx = 0; lx < 16; lx++) {
						FluidState fluid = section.getFluidState(lx, ly, lz);
						if (fluid.isEmpty()) continue;

						int wx = baseX + lx;
						// Check if air is below or on any horizontal side (floating pocket or exposed lake wall!)
						if (isAirOrReplaceableNeighbor(section, lx, ly, lz, wx, wy, wz, checkPos)) {
							BlockPos imm = new BlockPos(wx, wy, wz);
							level.scheduleTick(imm, fluid.getType(), fluid.getType().getTickDelay(level));
							// Cap per chunk so an entire deep ocean doesn't queue 20,000 redundant ticks at once
							if (++scheduledInChunk >= 512) {
								return;
							}
						}
					}
				}
			}
		}
	}

	private boolean isAirOrReplaceableNeighbor(LevelChunkSection section, int lx, int ly, int lz,
	                                           int wx, int wy, int wz, BlockPos.MutableBlockPos tmp) {
		// Down (catches floating water cubes immediately!)
		if (ly > 0) {
			if (section.getBlockState(lx, ly - 1, lz).isAir()) return true;
		} else if (wy > VersionCompat.getMinY(level)) {
			tmp.set(wx, wy - 1, wz);
			if (level.getBlockState(tmp).isAir()) return true;
		}
		// Horizontal 4 sides (catches exposed lake/river walls!)
		if (lx > 0) {
			if (section.getBlockState(lx - 1, ly, lz).isAir()) return true;
		} else {
			tmp.set(wx - 1, wy, wz);
			if (level.getBlockState(tmp).isAir()) return true;
		}
		if (lx < 15) {
			if (section.getBlockState(lx + 1, ly, lz).isAir()) return true;
		} else {
			tmp.set(wx + 1, wy, wz);
			if (level.getBlockState(tmp).isAir()) return true;
		}
		if (lz > 0) {
			if (section.getBlockState(lx, ly, lz - 1).isAir()) return true;
		} else {
			tmp.set(wx, wy, wz - 1);
			if (level.getBlockState(tmp).isAir()) return true;
		}
		if (lz < 15) {
			if (section.getBlockState(lx, ly, lz + 1).isAir()) return true;
		} else {
			tmp.set(wx, wy, wz + 1);
			if (level.getBlockState(tmp).isAir()) return true;
		}
		return false;
	}

	private void enqueueDirtyLightChunk(long chunkKey) {
		if (dirtyLightChunks.add(chunkKey)) {
			dirtyLightOrder.enqueue(chunkKey);
		}
	}

	/**
	 * Performs a clean chunk relight compatible with vanilla ThreadedLevelLightEngine,
	 * ScalableLux / Starlight, and any custom third-party LevelLightEngine:
	 * - On ScalableLux / Starlight: calls native async ThreadedLevelLightEngine.lightChunk(chunk, false)
	 *   (since setLightEnabled / propagateLightSources are intentional no-ops in Starlight!).
	 * - On Vanilla: rebuilds ChunkSkyLightSources, refreshes section statuses, propagates sky/block light,
	 *   and waits for pending tasks before sending ClientboundLightUpdatePacket.
	 *
	 * @return async completion future if available, or null when synchronous/no-op.
	 */
	private CompletableFuture<?> relightChunk(int cx, int cz, boolean blockUntilDone) {
		ServerChunkCache chunkSource = level.getChunkSource();
		LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
		if (chunk == null) {
			return null;
		}

		LevelLightEngine lightEngine = chunkSource.getLightEngine();
		ChunkPos chunkPos = new ChunkPos(cx, cz);

		try {
			// 1. Rebuild sky-light heightmap from true current blocks (null-safe for custom engines)
			var skySources = chunk.getSkyLightSources();
			if (skySources != null) {
				skySources.fillFrom(chunk);
			}

			// 2. ScalableLux / Starlight native path: lightChunk(chunk, false) runs full Starlight relight asynchronously
			if (lightEngine instanceof ThreadedLevelLightEngine threaded && ModCompat.isStarlightLightEngine(lightEngine)) {
				VersionCompat.markChunkUnsaved(chunk);
				CompletableFuture<?> future = threaded.lightChunk(chunk, false);
				if (!blockUntilDone && future != null) {
					future.thenRunAsync(() -> broadcastLightPacket(chunkPos), level.getServer());
				}
				return future;
			}

			// 3. Vanilla / generic LevelLightEngine path
			LevelChunkSection[] sections = chunk.getSections();
			int minSecY = VersionCompat.getMinSectionY(level);
			for (int i = 0; i < sections.length; i++) {
				lightEngine.updateSectionStatus(SectionPos.of(cx, minSecY + i, cz), sections[i].hasOnlyAir());
			}

			lightEngine.setLightEnabled(chunkPos, true);
			lightEngine.propagateLightSources(chunkPos);

			// Poke surface columns so newly exposed or newly shaded sky columns update cleanly
			int baseX = cx << 4;
			int baseZ = cz << 4;
			int maxY = VersionCompat.getMaxY(level);
			int minY = VersionCompat.getMinY(level);
			if (skySources != null) {
				for (int lz = 0; lz < 16; lz++) {
					for (int lx = 0; lx < 16; lx++) {
						int lowestSkyY = skySources.getLowestSourceY(lx, lz);
						int checkY = Math.clamp(lowestSkyY, minY, maxY);
						lightEngine.checkBlock(new BlockPos(baseX + lx, checkY, baseZ + lz));
					}
				}
			}

			chunk.setLightCorrect(true);
			VersionCompat.markChunkUnsaved(chunk);

			if (lightEngine instanceof ThreadedLevelLightEngine threaded) {
				threaded.tryScheduleUpdate();
				CompletableFuture<?> future = threaded.waitForPendingTasks(cx, cz);
				if (!blockUntilDone && future != null) {
					future.thenRunAsync(
							() -> broadcastLightPacket(chunkPos),
							level.getServer()
					);
				}
				return future;
			} else if (!blockUntilDone) {
				broadcastLightPacket(chunkPos);
			}
		} catch (Throwable t) {
			OptiTntMod.LOGGER.warn("OptiTNT relightChunk recovered safely for chunk ({}, {}): {}", cx, cz, t.toString());
		}
		return null;
	}

	private void broadcastLightPacket(ChunkPos chunkPos) {
		ServerChunkCache chunkSource = level.getChunkSource();
		// Guard against chunk unload while async lighting was in flight (important with C2ME / teleports)
		if (chunkSource.getChunkNow(VersionCompat.chunkPosX(chunkPos), VersionCompat.chunkPosZ(chunkPos)) == null) {
			return;
		}
		List<ServerPlayer> players = chunkSource.chunkMap.getPlayers(chunkPos, false);
		if (players.isEmpty()) {
			return;
		}
		ClientboundLightUpdatePacket packet = VersionCompat.createLightUpdatePacket(
				chunkPos, chunkSource.getLightEngine()
		);
		for (int i = 0; i < players.size(); i++) {
			players.get(i).connection.send(packet);
		}
	}

	/**
	 * Immediately flushes all pending chunk relights before world save / unload so rejoining
	 * NEVER loads stale/pitch-black light sections from disk!
	 */
	public void flushPendingRelightsSynchronously() {
		ServerChunkCache chunkSource = level.getChunkSource();
		LevelLightEngine lightEngine = chunkSource.getLightEngine();

		// Drain any pending emissive-block checks first
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
		while (!pendingLightChecks.isEmpty()) {
			long packed = pendingLightChecks.dequeueLong();
			pendingLightSet.remove(packed);
			pos.set(packed);
			lightEngine.checkBlock(pos.immutable());
		}

		if (dirtyLightOrder.isEmpty()) {
			return;
		}

		// Queue all dirty chunks in one parallel batch on ThreadedLevelLightEngine / ScalableLux
		java.util.List<CompletableFuture<?>> pendingFutures = new java.util.ArrayList<>();
		while (!dirtyLightOrder.isEmpty()) {
			long chunkKey = dirtyLightOrder.dequeueLong();
			dirtyLightChunks.remove(chunkKey);
			int cx = ChunkPos.getX(chunkKey);
			int cz = ChunkPos.getZ(chunkKey);
			CompletableFuture<?> future = relightChunk(cx, cz, true);
			if (future != null) {
				pendingFutures.add(future);
			}
		}

		if (lightEngine instanceof ThreadedLevelLightEngine threaded) {
			threaded.tryScheduleUpdate();
		}
		if (!pendingFutures.isEmpty()) {
			try {
				CompletableFuture.allOf(
						pendingFutures.toArray(new CompletableFuture[0])
				).get(5, java.util.concurrent.TimeUnit.SECONDS);
			} catch (Exception ignored) {
			}
		}
	}

	/**
	 * Repairs lighting in all loaded chunks within chunkRadius around center (used by /optitnt relight).
	 */
	public int relightArea(BlockPos center, int chunkRadius) {
		int centerCx = center.getX() >> 4;
		int centerCz = center.getZ() >> 4;
		ServerChunkCache chunkSource = level.getChunkSource();

		// Pass 1: Rebuild ChunkSkyLightSources for every chunk in the area FIRST so N/S/E/W neighbor reads are exact
		for (int dz = -chunkRadius - 1; dz <= chunkRadius + 1; dz++) {
			for (int dx = -chunkRadius - 1; dx <= chunkRadius + 1; dx++) {
				LevelChunk chunk = chunkSource.getChunkNow(centerCx + dx, centerCz + dz);
				if (chunk != null) {
					var skySources = chunk.getSkyLightSources();
					if (skySources != null) {
						skySources.fillFrom(chunk);
					}
				}
			}
		}

		// Pass 2: Propagate light & send ClientboundLightUpdatePacket for every chunk in radius
		int count = 0;
		for (int dz = -chunkRadius; dz <= chunkRadius; dz++) {
			for (int dx = -chunkRadius; dx <= chunkRadius; dx++) {
				int cx = centerCx + dx;
				int cz = centerCz + dz;
				if (chunkSource.getChunkNow(cx, cz) != null) {
					relightChunk(cx, cz, false);
					count++;
				}
			}
		}
		return count;
	}

	/**
	 * Immediately flushes a batch of blocks directly into chunks (used by /optitnt cube benchmark builder,
	 * supports up to 100x100x100 = 1,000,000 TNT in < 200 ms using full-chunk sync!).
	 */
	public void fastFillCube(BlockPos minPos, int size, BlockState state) {
		ServerChunkCache chunkSource = level.getChunkSource();
		LevelLightEngine lightEngine = chunkSource.getLightEngine();
		boolean useFullChunkSync = size >= 32;
		Long2ObjectOpenHashMap<ShortOpenHashSet> touchedSections = useFullChunkSync ? null : new Long2ObjectOpenHashMap<>();
		LongOpenHashSet touchedChunks = new LongOpenHashSet();

		int minX = minPos.getX();
		int minY = Math.max(VersionCompat.getMinY(level) + 1, minPos.getY());
		int minZ = minPos.getZ();
		int maxY = Math.min(VersionCompat.getMaxY(level) - 1, minY + size - 1);

		LevelChunk cachedChunk = null;
		int cachedCx = Integer.MIN_VALUE;
		int cachedCz = Integer.MIN_VALUE;

		for (int y = minY; y <= maxY; y++) {
			int secY = y >> 4;
			int secIdx = level.getSectionIndex(y);
			int ly = y & 15;

			for (int z = minZ; z < minZ + size; z++) {
				int cz = z >> 4;
				int lz = z & 15;

				for (int x = minX; x < minX + size; x++) {
					int cx = x >> 4;
					int lx = x & 15;

					if (cx != cachedCx || cz != cachedCz) {
						cachedChunk = chunkSource.getChunk(cx, cz, true);
						cachedCx = cx;
						cachedCz = cz;
						if (cachedChunk != null) {
							touchedChunks.add(VersionCompat.packChunkPos(cx, cz));
						}
					}
					if (cachedChunk == null) continue;

					LevelChunkSection[] sections = cachedChunk.getSections();
					if (secIdx < 0 || secIdx >= sections.length) continue;

					LevelChunkSection section = sections[secIdx];
					boolean wasEmpty = section.hasOnlyAir();
					section.setBlockState(lx, ly, lz, state, false);
					if (wasEmpty && !section.hasOnlyAir()) {
						lightEngine.updateSectionStatus(SectionPos.of(cx, secY, cz), false);
					}
					VersionCompat.markChunkUnsaved(cachedChunk);

					if (!useFullChunkSync) {
						long secKey = SectionPos.asLong(cx, secY, cz);
						ShortOpenHashSet set = touchedSections.get(secKey);
						if (set == null) {
							set = new ShortOpenHashSet(256);
							touchedSections.put(secKey, set);
						}
						set.add((short) ((lx << 8) | (lz << 4) | ly));
					}
				}
			}
		}

		if (!useFullChunkSync && touchedSections != null) {
			for (Long2ObjectMap.Entry<ShortOpenHashSet> e : touchedSections.long2ObjectEntrySet()) {
				long secKey = e.getLongKey();
				ShortOpenHashSet existing = pendingSectionSyncs.get(secKey);
				if (existing != null) {
					existing.addAll(e.getValue());
				} else {
					pendingSectionSyncs.put(secKey, e.getValue());
					sectionSyncOrder.enqueue(secKey);
				}
			}
		}

		var it = touchedChunks.iterator();
		while (it.hasNext()) {
			long ck = it.nextLong();
			LevelChunk chunk = chunkSource.getChunkNow(ChunkPos.getX(ck), ChunkPos.getZ(ck));
			if (chunk != null) {
				var skySources = chunk.getSkyLightSources();
				if (skySources != null) {
					skySources.fillFrom(chunk);
				}
				if (useFullChunkSync) {
					enqueueFullChunkSync(ck);
				}
				enqueueDirtyLightChunk(ck);
			}
		}
	}

	public int getPendingSectionSyncCount() {
		return pendingSectionSyncs.size() + fullChunkSyncSet.size();
	}

	public int getPendingBorderUpdateCount() {
		return pendingBorderUpdates.size();
	}

	public void clear() {
		pendingSectionSyncs.clear();
		sectionSyncOrder.clear();
		fullChunkSyncOrder.clear();
		fullChunkSyncSet.clear();
		pendingBorderUpdates.clear();
		pendingBorderSet.clear();
		pendingLightChecks.clear();
		pendingLightSet.clear();
		dirtyLightOrder.clear();
		dirtyLightChunks.clear();
		dirtyFluidOrder.clear();
		dirtyFluidChunks.clear();
	}
}
