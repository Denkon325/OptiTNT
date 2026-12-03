package com.optitnt.command;

import com.optitnt.OptiTntMod;
import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.tnt.VirtualTntManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;

import java.util.List;

/**
 * Rigorous in-world A/B benchmark runner comparing OptiTNT vs Pure Vanilla on identical TNT cubes.
 * Measures exact wall-clock completion time, game ticks, worst tick spike, effective TPS,
 * and ground-truth destroyed block volume (counting every AIR voxel left in the blast zone).
 */
public final class TntBenchmarkRunner {
	private static final long TIMEOUT_MS = 180_000L; // 3 minutes safety cap for extreme vanilla runs
	private static ActiveBench active = null;

	private TntBenchmarkRunner() {
	}

	public static boolean isRunning() {
		return active != null;
	}

	public static void start(CommandSourceStack source, int size, boolean optiEnabled, BlockPos center) {
		if (active != null) {
			source.sendFailure(Component.literal("[OptiTNT Bench] A benchmark is already running!"));
			return;
		}

		ServerLevel level = source.getLevel();
		OptiTntConfig cfg = OptiTntConfig.get();
		boolean previousEnabled = cfg.enabled;

		// Ensure clean slate before starting
		VirtualTntManager mgr = VirtualTntManager.get(level);
		mgr.clearAll();

		int scanRadius = size / 2 + 48;
		AABB clearBox = new AABB(
				center.getX() - scanRadius, center.getY() - scanRadius, center.getZ() - scanRadius,
				center.getX() + scanRadius, center.getY() + scanRadius, center.getZ() + scanRadius
		);
		for (Entity e : level.getEntities((Entity) null, clearBox, ent -> ent instanceof PrimedTnt || ent instanceof ItemEntity)) {
			e.discard();
		}

		// Force-load chunks in scan area
		int minCx = (center.getX() - scanRadius) >> 4;
		int maxCx = (center.getX() + scanRadius) >> 4;
		int minCz = (center.getZ() - scanRadius) >> 4;
		int maxCz = (center.getZ() + scanRadius) >> 4;
		for (int cx = minCx; cx <= maxCx; cx++) {
			for (int cz = minCz; cz <= maxCz; cz++) {
				level.getChunkSource().getChunk(cx, cz, true);
			}
		}

		// Place solid TNT cube centered at `center`
		int half = size / 2;
		BlockPos minCorner = new BlockPos(center.getX() - half, center.getY() - half, center.getZ() - half);
		mgr.getChunkApplicator().fastFillCube(minCorner, size, Blocks.TNT.defaultBlockState());

		// Set mode BEFORE igniting
		cfg.enabled = optiEnabled;

		// Ignite exact center block of the cube (identical trigger for vanilla and OptiTNT)
		if (VersionCompat.primeTntBlock(level, center)) {
			level.setBlock(center, Blocks.AIR.defaultBlockState(), 2);
		}

		long now = System.nanoTime();
		active = new ActiveBench(
				source, level, size, optiEnabled, previousEnabled,
				center, scanRadius, now, level.getGameTime()
		);

		String modeName = optiEnabled ? ("OPTITNT:" + cfg.simulationMode) : "VANILLA";
		String startMsg = String.format(
				"[BENCH START] Mode=%s | Cube=%dx%dx%d (%d TNT) | Center=%s",
				modeName, size, size, size, size * size * size, center.toShortString()
		);
		OptiTntMod.LOGGER.info(startMsg);
		source.sendSuccess(() -> Component.literal(startMsg), false);
	}

	public static void tick(ServerLevel level) {
		if (active == null || active.level != level) {
			return;
		}

		long now = System.nanoTime();
		double tickDeltaMs = (now - active.lastTickNanos) / 1_000_000.0;
		active.lastTickNanos = now;
		active.ticksElapsed++;
		if (active.ticksElapsed > 1 && tickDeltaMs > active.maxTickMs) {
			active.maxTickMs = tickDeltaMs;
		}

		VirtualTntManager mgr = VirtualTntManager.get(level);
		int virtualCount = mgr.getVirtualTntCount();

		AABB searchBox = new AABB(
				active.center.getX() - active.scanRadius, active.center.getY() - active.scanRadius, active.center.getZ() - active.scanRadius,
				active.center.getX() + active.scanRadius, active.center.getY() + active.scanRadius, active.center.getZ() + active.scanRadius
		);
		List<PrimedTnt> vanillaTnts = level.getEntitiesOfClass(PrimedTnt.class, searchBox);
		int vanillaCount = vanillaTnts.size();
		int totalActive = virtualCount + vanillaCount;

		if (totalActive > active.peakActiveTnt) {
			active.peakActiveTnt = totalActive;
		}

		if (totalActive > 0) {
			active.idleTicks = 0;
			active.lastActiveNanos = now;
			active.lastActiveTick = active.ticksElapsed;
		} else {
			active.idleTicks++;
		}

		long elapsedMs = (now - active.startNanos) / 1_000_000L;
		if (elapsedMs - active.lastProgressLogMs >= 10_000L) {
			active.lastProgressLogMs = elapsedMs;
			OptiTntMod.LOGGER.info(String.format(
					"[BENCH PROGRESS] Mode=%s Cube=%d | elapsed=%.1fs | ticks=%d | active=%d (virt=%d, van=%d) | maxTick=%.1fms",
					active.optiEnabled ? "OPTITNT" : "VANILLA", active.size,
					elapsedMs / 1000.0, active.ticksElapsed, totalActive, virtualCount, vanillaCount, active.maxTickMs
			));
		}

		boolean finished = active.idleTicks >= 10;
		boolean timedOut = elapsedMs >= TIMEOUT_MS;

		if (finished || timedOut) {
			finish(active, timedOut, totalActive);
			active = null;
		}
	}

	private static void finish(ActiveBench b, boolean timedOut, int remainingTnt) {
		double totalWallSec = (b.lastActiveNanos - b.startNanos) / 1_000_000_000.0;
		int activeTicks = Math.max(1, b.lastActiveTick);
		double avgMspt = (totalWallSec * 1000.0) / activeTicks;
		double effTps = Math.min(20.0, activeTicks / Math.max(0.001, totalWallSec));

		// Count EVERY AIR block inside the bounding box directly via LevelChunkSection (exact ground truth!)
		int totalAir = countAirBlocksFast(b.level, b.center, b.scanRadius);
		int tntBlocks = b.size * b.size * b.size;
		int stoneDestroyed = Math.max(0, totalAir - tntBlocks);

		// Count remaining ItemEntities (drop pressure diagnostic)
		AABB box = new AABB(
				b.center.getX() - b.scanRadius, b.center.getY() - b.scanRadius, b.center.getZ() - b.scanRadius,
				b.center.getX() + b.scanRadius, b.center.getY() + b.scanRadius, b.center.getZ() + b.scanRadius
		);
		int itemEntities = b.level.getEntitiesOfClass(ItemEntity.class, box).size();

		// Clean up leftover entities so subsequent benchmarks start clean
		for (Entity e : b.level.getEntities((Entity) null, box, ent -> ent instanceof PrimedTnt || ent instanceof ItemEntity)) {
			e.discard();
		}
		VirtualTntManager.get(b.level).clearAll();
		OptiTntConfig.get().enabled = b.previousEnabled;

		String result = String.format(
				"[BENCH RESULT] Mode=%s | Cube=%dx%dx%d (%d TNT) | Status=%s | Time=%.2fs (%d ticks) | EffTPS=%.1f | AvgMSPT=%.2fms | PeakTick=%.1fms | TotalDestroyed=%d (Stone=%d + TNT=%d) | PeakActiveTNT=%d | RemainingTNT=%d | ItemEntities=%d",
				b.optiEnabled ? ("OPTITNT:" + OptiTntConfig.get().simulationMode) : "VANILLA",
				b.size, b.size, b.size, tntBlocks,
				timedOut ? "TIMEOUT_180S" : "DONE",
				totalWallSec, activeTicks,
				effTps, avgMspt, b.maxTickMs,
				totalAir, stoneDestroyed, tntBlocks,
				b.peakActiveTnt, remainingTnt, itemEntities
		);
		OptiTntMod.LOGGER.info(result);
		b.source.sendSuccess(() -> Component.literal(result), false);
	}

	private static int countAirBlocksFast(ServerLevel level, BlockPos center, int radius) {
		ServerChunkCache chunkSource = level.getChunkSource();
		int minX = center.getX() - radius;
		int maxX = center.getX() + radius;
		int minY = Math.max(VersionCompat.getMinY(level) + 1, center.getY() - radius);
		int maxY = Math.min(VersionCompat.getMaxY(level) - 1, center.getY() + radius);
		int minZ = center.getZ() - radius;
		int maxZ = center.getZ() + radius;

		int minCx = minX >> 4;
		int maxCx = maxX >> 4;
		int minCz = minZ >> 4;
		int maxCz = maxZ >> 4;

		int airCount = 0;
		for (int cz = minCz; cz <= maxCz; cz++) {
			int bz0 = Math.max(minZ, cz << 4) & 15;
			int bz1 = Math.min(maxZ, (cz << 4) + 15) & 15;
			for (int cx = minCx; cx <= maxCx; cx++) {
				LevelChunk chunk = chunkSource.getChunkNow(cx, cz);
				if (chunk == null) continue;
				int bx0 = Math.max(minX, cx << 4) & 15;
				int bx1 = Math.min(maxX, (cx << 4) + 15) & 15;
				LevelChunkSection[] sections = chunk.getSections();

				int minSecY = minY >> 4;
				int maxSecY = maxY >> 4;
				for (int secY = minSecY; secY <= maxSecY; secY++) {
					int secIdx = level.getSectionIndexFromSectionY(secY);
					if (secIdx < 0 || secIdx >= sections.length) continue;
					LevelChunkSection sec = sections[secIdx];
					int by0 = Math.max(minY, secY << 4) & 15;
					int by1 = Math.min(maxY, (secY << 4) + 15) & 15;

					if (sec.hasOnlyAir()) {
						airCount += (bx1 - bx0 + 1) * (by1 - by0 + 1) * (bz1 - bz0 + 1);
						continue;
					}

					for (int ly = by0; ly <= by1; ly++) {
						for (int lz = bz0; lz <= bz1; lz++) {
							for (int lx = bx0; lx <= bx1; lx++) {
								if (sec.getBlockState(lx, ly, lz).isAir()) {
									airCount++;
								}
							}
						}
					}
				}
			}
		}
		return airCount;
	}

	private static final class ActiveBench {
		final CommandSourceStack source;
		final ServerLevel level;
		final int size;
		final boolean optiEnabled;
		final boolean previousEnabled;
		final BlockPos center;
		final int scanRadius;
		final long startNanos;
		final long startGameTick;

		long lastTickNanos;
		long lastActiveNanos;
		long lastProgressLogMs = 0;
		int ticksElapsed = 0;
		int lastActiveTick = 0;
		int idleTicks = 0;
		int peakActiveTnt = 1;
		double maxTickMs = 0.0;

		ActiveBench(CommandSourceStack source, ServerLevel level, int size, boolean optiEnabled,
		            boolean previousEnabled, BlockPos center, int scanRadius, long startNanos, long startGameTick) {
			this.source = source;
			this.level = level;
			this.size = size;
			this.optiEnabled = optiEnabled;
			this.previousEnabled = previousEnabled;
			this.center = center;
			this.scanRadius = scanRadius;
			this.startNanos = startNanos;
			this.lastTickNanos = startNanos;
			this.lastActiveNanos = startNanos;
			this.startGameTick = startGameTick;
		}
	}
}
