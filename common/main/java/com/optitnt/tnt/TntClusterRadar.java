package com.optitnt.tnt;

import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Early Pre-Scan Radar:
 * The moment a single TNT is ignited, performs an ultra-fast bounded scan directly against
 * LevelChunkSections (zero BlockPos allocations) to detect whether a large TNT deposit is nearby.
 * If detected, arms OptiTNT mass mode BEFORE the very first detonation occurs, eliminating even
 * the initial vanilla PrimedTnt lag spike.
 */
public final class TntClusterRadar {
	private static final int MAX_VISITED_BLOCKS = 4096;

	// Thread-local scratch buffers so radar scans allocate zero heap memory on hot paths
	private static final ThreadLocal<ScanBuffers> BUFFERS = ThreadLocal.withInitial(ScanBuffers::new);

	private static final int[] DX = {1, -1, 0, 0, 0, 0};
	private static final int[] DY = {0, 0, 1, -1, 0, 0};
	private static final int[] DZ = {0, 0, 0, 0, 1, -1};

	private TntClusterRadar() {
	}

	public static boolean scanForMassDeposit(ServerLevel level, BlockPos origin) {
		return scanForMassDeposit(level, origin, false);
	}

	/**
	 * Scans around origin for nearby TNT blocks (both touching chain clusters and within blast radius).
	 * Returns true if the TNT count reaches or exceeds the configured radar threshold.
	 * When redstone/water/dispenser contraption signals are detected and preserveRedstoneContraptions is enabled,
	 * raises the threshold to cfg.redstoneContraptionLimit (default 256) and arms a contraption grace window
	 * so TNT cannons and player-launchers remain 100% pure Tier-0 Optimized Vanilla!
	 */
	public static boolean scanForMassDeposit(ServerLevel level, BlockPos origin, boolean redstoneIgnited) {
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled || !cfg.radarEnabled) {
			return false;
		}

		int radius = cfg.radarRadius;
		int threshold = cfg.radarThreshold;
		int ox = origin.getX();
		int oy = origin.getY();
		int oz = origin.getZ();

		int minY = VersionCompat.getMinY(level);
		int maxY = VersionCompat.getMaxY(level);

		// Contraption awareness: redstone-powered TNT, dispensers, and water launchers stay in 100% pure
		// Tier-0 Optimized Vanilla up to cfg.redstoneContraptionLimit (default 256 TNTs), while giant
		// 500–1,000,000 TNT monoliths lit by redstone STILL trigger OptiTNT mass mode immediately!
		if (cfg.preserveRedstoneContraptions
				&& (redstoneIgnited || isNearWaterOrRedstoneContraption(level, ox, oy, oz, minY, maxY))) {
			VirtualTntManager.get(level).markContraptionWindow(140);
			threshold = Math.max(threshold, cfg.redstoneContraptionLimit);
		}

		// 1. Fast direct check inside immediate blast box (radius <= 5) first - catches spaced TNT grids too
		int found = 0;
		int checkR = Math.min(radius, 5);
		LevelChunk cachedChunk = null;
		int cachedCx = Integer.MIN_VALUE;
		int cachedCz = Integer.MIN_VALUE;

		for (int dy = -checkR; dy <= checkR; dy++) {
			int wy = oy + dy;
			if (wy < minY || wy > maxY) continue;
			int sectionIdx = level.getSectionIndex(wy);

			for (int dz = -checkR; dz <= checkR; dz++) {
				int wz = oz + dz;
				int cz = wz >> 4;
				for (int dx = -checkR; dx <= checkR; dx++) {
					int wx = ox + dx;
					int cx = wx >> 4;
					if (cx != cachedCx || cz != cachedCz) {
						cachedChunk = level.getChunkSource().getChunkNow(cx, cz);
						cachedCx = cx;
						cachedCz = cz;
					}
					if (cachedChunk == null) continue;
					LevelChunkSection[] sections = cachedChunk.getSections();
					if (sectionIdx < 0 || sectionIdx >= sections.length) continue;
					LevelChunkSection section = sections[sectionIdx];
					if (section.hasOnlyAir()) continue;

					BlockState state = section.getBlockState(wx & 15, wy & 15, wz & 15);
					if (state.is(Blocks.TNT)) {
						found++;
						if (found >= threshold) {
							return true;
						}
					}
				}
			}
		}

		// 2. If we found at least 2 TNTs nearby and radius > 5, run a fast connected BFS up to full radarRadius
		if (found >= 2 && radius > 5) {
			return connectedBfsScan(level, ox, oy, oz, radius, threshold, minY, maxY);
		}
		return false;
	}

	private static boolean connectedBfsScan(ServerLevel level, int ox, int oy, int oz,
	                                        int radius, int threshold, int minY, int maxY) {
		ScanBuffers buf = BUFFERS.get();
		int span = radius * 2 + 1;
		int totalCells = span * span * span;
		buf.ensureVisited(totalCells);
		int stamp = ++buf.visitStamp;
		if (stamp == 0) {
			java.util.Arrays.fill(buf.visited, 0);
			stamp = ++buf.visitStamp;
		}

		int head = 0;
		int tail = 0;
		// Seed BFS with all TNT found within immediate 3x3x3 around origin
		for (int dy = -2; dy <= 2; dy++) {
			int wy = oy + dy;
			if (wy < minY || wy > maxY) continue;
			for (int dz = -2; dz <= 2; dz++) {
				for (int dx = -2; dx <= 2; dx++) {
					int idx = ((dy + radius) * span + (dz + radius)) * span + (dx + radius);
					buf.visited[idx] = stamp;
					if (isTntFast(level, ox + dx, wy, oz + dz)) {
						buf.qx[tail] = dx;
						buf.qy[tail] = dy;
						buf.qz[tail] = dz;
						tail++;
						if (tail >= threshold) {
							return true;
						}
					}
				}
			}
		}

		int tntFound = tail;
		int steps = 0;
		while (head < tail && steps < MAX_VISITED_BLOCKS) {
			int cx = buf.qx[head];
			int cy = buf.qy[head];
			int cz = buf.qz[head];
			head++;
			steps++;

			for (int dir = 0; dir < 6; dir++) {
				int nx = cx + DX[dir];
				int ny = cy + DY[dir];
				int nz = cz + DZ[dir];
				if (Math.abs(nx) > radius || Math.abs(ny) > radius || Math.abs(nz) > radius) continue;
				int wy = oy + ny;
				if (wy < minY || wy > maxY) continue;

				int idx = ((ny + radius) * span + (nz + radius)) * span + (nx + radius);
				if (buf.visited[idx] == stamp) continue;
				buf.visited[idx] = stamp;

				if (isTntFast(level, ox + nx, wy, oz + nz)) {
					tntFound++;
					if (tntFound >= threshold) {
						return true;
					}
					if (tail < MAX_VISITED_BLOCKS) {
						buf.qx[tail] = nx;
						buf.qy[tail] = ny;
						buf.qz[tail] = nz;
						tail++;
					}
				}
			}
		}
		return false;
	}

	public static boolean isNearWaterOrRedstoneContraption(ServerLevel level, BlockPos pos) {
		return isNearWaterOrRedstoneContraption(level, pos.getX(), pos.getY(), pos.getZ(),
				VersionCompat.getMinY(level), VersionCompat.getMaxY(level));
	}

	private static boolean isNearWaterOrRedstoneContraption(ServerLevel level, int ox, int oy, int oz, int minY, int maxY) {
		for (int dy = -2; dy <= 2; dy++) {
			int wy = oy + dy;
			if (wy < minY || wy > maxY) continue;
			for (int dz = -2; dz <= 2; dz++) {
				for (int dx = -2; dx <= 2; dx++) {
					LevelChunk chunk = level.getChunkSource().getChunkNow((ox + dx) >> 4, (oz + dz) >> 4);
					if (chunk == null) continue;
					int secIdx = level.getSectionIndex(wy);
					LevelChunkSection[] sections = chunk.getSections();
					if (secIdx < 0 || secIdx >= sections.length) continue;
					LevelChunkSection sec = sections[secIdx];
					if (sec.hasOnlyAir()) continue;
					BlockState st = sec.getBlockState((ox + dx) & 15, wy & 15, (oz + dz) & 15);
					if (!st.getFluidState().isEmpty()
							|| st.is(Blocks.DISPENSER)
							|| st.is(Blocks.REDSTONE_WIRE)
							|| st.is(Blocks.REPEATER)
							|| st.is(Blocks.COMPARATOR)
							|| st.is(Blocks.OBSERVER)
							|| st.is(Blocks.PISTON)
							|| st.is(Blocks.STICKY_PISTON)
							|| st.isSignalSource()) {
						return true;
					}
				}
			}
		}
		return false;
	}

	private static boolean isTntFast(ServerLevel level, int wx, int wy, int wz) {
		LevelChunk chunk = level.getChunkSource().getChunkNow(wx >> 4, wz >> 4);
		if (chunk == null) return false;
		int sectionIdx = level.getSectionIndex(wy);
		LevelChunkSection[] sections = chunk.getSections();
		if (sectionIdx < 0 || sectionIdx >= sections.length) return false;
		LevelChunkSection section = sections[sectionIdx];
		return !section.hasOnlyAir() && section.getBlockState(wx & 15, wy & 15, wz & 15).is(Blocks.TNT);
	}

	private static final class ScanBuffers {
		final int[] qx = new int[MAX_VISITED_BLOCKS];
		final int[] qy = new int[MAX_VISITED_BLOCKS];
		final int[] qz = new int[MAX_VISITED_BLOCKS];
		int[] visited = new int[0];
		int visitStamp = 1;

		void ensureVisited(int size) {
			if (visited.length < size) {
				visited = new int[size];
			}
		}
	}
}
