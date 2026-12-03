package com.optitnt.mixin;

import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.tnt.TntClusterRadar;
import com.optitnt.tnt.VirtualTntManager;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks vanilla TNT ignition and chain-explosion wakeups on MC 1.21.1.
 */
@Mixin(value = TntBlock.class, priority = 1100)
public abstract class TntBlockMixin {

	@Inject(
			method = "explode(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;)V",
			at = @At(value = "NEW", target = "net/minecraft/world/entity/item/PrimedTnt"),
			cancellable = true,
			require = 0
	)
	private static void optitnt$onPrimeTnt(Level level, BlockPos pos, LivingEntity igniter, CallbackInfo ci) {
		if (!(level instanceof ServerLevel serverLevel)) {
			return;
		}
		BlockState currentAtPos = serverLevel.getBlockState(pos);
		if (!currentAtPos.isAir() && !currentAtPos.is(Blocks.TNT)) {
			return;
		}
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled) {
			return;
		}

		VirtualTntManager manager = VirtualTntManager.get(serverLevel);
		boolean redstoneIgnited = (igniter == null && serverLevel.hasNeighborSignal(pos));

		if (!manager.isMassModeActive() && TntClusterRadar.scanForMassDeposit(serverLevel, pos, redstoneIgnited)) {
			manager.armMassMode(200);
		}

		if (manager.shouldAbsorbVanillaTnt()) {
			double angle = serverLevel.getRandom().nextDouble() * (Math.PI * 2.0);
			double vx = -Math.sin(angle) * 0.02;
			double vy = 0.2;
			double vz = -Math.cos(angle) * 0.02;

			manager.spawnVirtualTnt(
					pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
					vx, vy, vz,
					VersionCompat.DEFAULT_FUSE_TIME,
					4.0F
			);

			if (manager.getVirtualTntCount() <= 16) {
				serverLevel.playSound(null, pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5,
						SoundEvents.TNT_PRIMED, SoundSource.BLOCKS, 1.0F, 1.0F);
			}
			ci.cancel();
		}
	}

	@Inject(method = "wasExploded", at = @At("HEAD"), cancellable = true, require = 0)
	private void optitnt$onWasExploded(Level level, BlockPos pos, Explosion explosion, CallbackInfo ci) {
		if (!(level instanceof ServerLevel serverLevel)) {
			return;
		}
		if (((Object) this).getClass() != TntBlock.class) {
			return;
		}
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled) {
			return;
		}

		VirtualTntManager manager = VirtualTntManager.get(serverLevel);
		if (!manager.isMassModeActive() && TntClusterRadar.scanForMassDeposit(serverLevel, pos)) {
			manager.armMassMode(200);
		}

		if (manager.shouldAbsorbVanillaTnt()) {
			double tx = pos.getX() + 0.5;
			double ty = pos.getY();
			double tz = pos.getZ() + 0.5;

			double angle = serverLevel.getRandom().nextDouble() * (Math.PI * 2.0);
			double vx = -Math.sin(angle) * 0.02;
			double vy = 0.2;
			double vz = -Math.cos(angle) * 0.02;

			if (explosion != null) {
				Vec3 center = explosion.center();
				double dx = tx - center.x;
				double dy = (ty + 0.5) - center.y;
				double dz = tz - center.z;
				double distSq = dx * dx + dy * dy + dz * dz;
				double maxDist = explosion.radius() * 2.0;
				if (distSq > 1.0E-4 && distSq < maxDist * maxDist) {
					double dist = Math.sqrt(distSq);
					double impact = (1.0 - dist / maxDist) * 0.65;
					double inv = 1.0 / dist;
					vx += dx * inv * impact;
					vy += dy * inv * impact + 0.1 * impact;
					vz += dz * inv * impact;
				}
			}

			int shortFuse = VersionCompat.getRandomShortFuse(serverLevel.getRandom());
			manager.spawnVirtualTnt(tx, ty, tz, vx, vy, vz, shortFuse, 4.0F);
			ci.cancel();
		}
	}
}
