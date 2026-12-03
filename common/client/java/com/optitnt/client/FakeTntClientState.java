package com.optitnt.client;

import com.optitnt.network.FakeTntSyncPayload;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Client-side state for sampled virtual TNT proxies.
 * Tracks server on-ground state and client floor collisions for smooth frame interpolation.
 */
public final class FakeTntClientState {
	private static final float GRAVITY = 0.04F;
	private static final float AIR_DRAG = 0.98F;
	private static final float GROUND_FRICTION = 0.7F;

	private static final BlockPos.MutableBlockPos COLLISION_POS = new BlockPos.MutableBlockPos();

	private static int totalVirtualCount = 0;
	private static int count = 0;
	private static int ticksSinceSync = 0;

	private static float[] prevX = new float[0];
	private static float[] prevY = new float[0];
	private static float[] prevZ = new float[0];
	private static float[] x = new float[0];
	private static float[] y = new float[0];
	private static float[] z = new float[0];
	private static float[] vx = new float[0];
	private static float[] vy = new float[0];
	private static float[] vz = new float[0];
	private static short[] fuse = new short[0];
	private static byte[] flags = new byte[0];

	private FakeTntClientState() {
	}

	public static void applySync(FakeTntSyncPayload payload) {
		totalVirtualCount = payload.totalVirtualCount();
		int n = payload.count();
		count = n;
		ticksSinceSync = 0;
		if (n == 0) {
			return;
		}

		if (x.length < n) {
			prevX = new float[n];
			prevY = new float[n];
			prevZ = new float[n];
			x = new float[n];
			y = new float[n];
			z = new float[n];
			vx = new float[n];
			vy = new float[n];
			vz = new float[n];
			fuse = new short[n];
			flags = new byte[n];
		}

		System.arraycopy(payload.x(), 0, x, 0, n);
		System.arraycopy(payload.y(), 0, y, 0, n);
		System.arraycopy(payload.z(), 0, z, 0, n);
		System.arraycopy(payload.vx(), 0, vx, 0, n);
		System.arraycopy(payload.vy(), 0, vy, 0, n);
		System.arraycopy(payload.vz(), 0, vz, 0, n);
		System.arraycopy(payload.fuse(), 0, fuse, 0, n);
		System.arraycopy(payload.flags(), 0, flags, 0, n);

		// Compute smooth previous-tick positions without ever rewinding an on-ground TNT into the floor!
		for (int i = 0; i < n; i++) {
			boolean onGround = (flags[i] & FakeTntSyncPayload.FLAG_ON_GROUND) != 0;
			prevX[i] = Math.abs(vx[i]) > 1.0E-4F ? x[i] - vx[i] : x[i];
			prevZ[i] = Math.abs(vz[i]) > 1.0E-4F ? z[i] - vz[i] : z[i];
			prevY[i] = (onGround || Math.abs(vy[i]) < 1.0E-4F) ? y[i] : y[i] - vy[i];
		}
	}

	public static void tickClient(ClientLevel level) {
		if (count == 0) {
			return;
		}
		// Auto-expire stale visuals if no packet arrives for 10 ticks
		if (++ticksSinceSync > 10) {
			clear();
			return;
		}

		int i = 0;
		while (i < count) {
			short f = (short) (fuse[i] - 1);
			if (f <= 0) {
				int last = --count;
				if (i < last) {
					prevX[i] = prevX[last];
					prevY[i] = prevY[last];
					prevZ[i] = prevZ[last];
					x[i] = x[last];
					y[i] = y[last];
					z[i] = z[last];
					vx[i] = vx[last];
					vy[i] = vy[last];
					vz[i] = vz[last];
					fuse[i] = fuse[last];
					flags[i] = flags[last];
				}
				continue;
			}
			fuse[i] = f;

			prevX[i] = x[i];
			prevY[i] = y[i];
			prevZ[i] = z[i];

			boolean onGround = (flags[i] & FakeTntSyncPayload.FLAG_ON_GROUND) != 0;

			// If resting on ground with zero upward velocity, check if floor still exists instead of sinking!
			if (onGround && vy[i] <= 0.001F) {
				if (hasSolidFloor(level, x[i], y[i] - 0.05F, z[i])) {
					vy[i] = 0.0F;
					x[i] += vx[i];
					z[i] += vz[i];
					vx[i] *= AIR_DRAG * GROUND_FRICTION;
					vz[i] *= AIR_DRAG * GROUND_FRICTION;
					if (Math.abs(vx[i]) < 1.0E-4F) vx[i] = 0.0F;
					if (Math.abs(vz[i]) < 1.0E-4F) vz[i] = 0.0F;
					i++;
					continue;
				} else {
					flags[i] = 0;
				}
			}

			// Airborne prediction with floor-crossing guard (never snaps upward onto a side wall in a pit!)
			float nextVy = vy[i] - GRAVITY;
			float nextX = x[i] + vx[i];
			float nextY = y[i] + nextVy;
			float nextZ = z[i] + vz[i];

			int prevFloorY = Mth.floor(y[i] + 1.0E-4F);
			int nextFloorY = Mth.floor(nextY);
			if (nextVy < 0.0F && nextFloorY < prevFloorY && hasSolidFloor(level, nextX, nextY, nextZ)) {
				nextY = nextFloorY + 1.0F;
				nextVy = 0.0F;
				flags[i] = FakeTntSyncPayload.FLAG_ON_GROUND;
				vx[i] *= AIR_DRAG * GROUND_FRICTION;
				vz[i] *= AIR_DRAG * GROUND_FRICTION;
			} else {
				vx[i] *= AIR_DRAG;
				nextVy *= AIR_DRAG;
				vz[i] *= AIR_DRAG;
			}

			x[i] = nextX;
			y[i] = nextY;
			z[i] = nextZ;
			vy[i] = nextVy;
			i++;
		}

		// Emit classic rising fuse smoke from visible fake TNTs (governed by SmartParticleManager)
		SmartParticleManager.emitFuseSmoke(level, x, y, z, count);
	}

	private static boolean hasSolidFloor(ClientLevel level, float px, float py, float pz) {
		int by = Mth.floor(py);
		int cx = Mth.floor(px);
		int cz = Mth.floor(pz);
		if (isSolidClient(level, cx, by, cz)) {
			return true;
		}
		int minX = Mth.floor(px - 0.45F);
		int maxX = Mth.floor(px + 0.45F);
		int minZ = Mth.floor(pz - 0.45F);
		int maxZ = Mth.floor(pz + 0.45F);
		if (minX == maxX && minZ == maxZ) {
			return false;
		}
		for (int bx = minX; bx <= maxX; bx++) {
			for (int bz = minZ; bz <= maxZ; bz++) {
				if (bx == cx && bz == cz) continue;
				if (isSolidClient(level, bx, by, bz)) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isSolidClient(ClientLevel level, int bx, int by, int bz) {
		COLLISION_POS.set(bx, by, bz);
		BlockState state = level.getBlockState(COLLISION_POS);
		return !state.isAir()
				&& state.getFluidState().isEmpty()
				&& !state.getCollisionShape(level, COLLISION_POS).isEmpty();
	}

	public static void clear() {
		totalVirtualCount = 0;
		count = 0;
		ticksSinceSync = 0;
	}

	public static int getCount() {
		return count;
	}

	public static int getTotalVirtualCount() {
		return totalVirtualCount;
	}

	public static float getInterpX(int i, float partialTicks) {
		return prevX[i] + (x[i] - prevX[i]) * partialTicks;
	}

	public static float getInterpY(int i, float partialTicks) {
		return prevY[i] + (y[i] - prevY[i]) * partialTicks;
	}

	public static float getInterpZ(int i, float partialTicks) {
		return prevZ[i] + (z[i] - prevZ[i]) * partialTicks;
	}

	public static float getInterpFuse(int i, float partialTicks) {
		return Math.max(0.0F, fuse[i] - partialTicks);
	}
}
