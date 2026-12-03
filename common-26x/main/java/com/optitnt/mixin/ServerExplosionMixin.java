package com.optitnt.mixin;

import com.optitnt.config.OptiTntConfig;
import com.optitnt.explosion.VanillaExplosionOptimizer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Tier 0 Optimization: Replaces vanilla ServerExplosion.calculateExplodedPositions() with
 * our local-3D-cached raycaster (100% identical vanilla crater, 3-5x faster).
 * Automatically skipped by OptiTntMixinPlugin when Lithium is installed, and skips custom
 * modded ServerExplosion subclasses so modded blast behavior is never altered.
 */
@Mixin(value = ServerExplosion.class, priority = 1100)
public abstract class ServerExplosionMixin {
	@Shadow @Final private ServerLevel level;
	@Shadow @Final private Vec3 center;
	@Shadow @Final private float radius;
	@Shadow @Final private ExplosionDamageCalculator damageCalculator;

	@Inject(method = "calculateExplodedPositions", at = @At("HEAD"), cancellable = true, require = 0)
	private void optitnt$optimizeVanillaRaycast(CallbackInfoReturnable<List<BlockPos>> cir) {
		// Never hijack custom modded ServerExplosion subclasses (nukes, spells, tech explosions)
		if (((Object) this).getClass() != ServerExplosion.class) {
			return;
		}
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled || !cfg.optimizeVanillaExplosions) {
			return;
		}
		List<BlockPos> optimized = VanillaExplosionOptimizer.calculateExplodedPositions(
				(Explosion) (Object) this,
				this.level,
				this.center,
				this.radius,
				this.damageCalculator
		);
		if (optimized != null) {
			cir.setReturnValue(optimized);
		}
	}
}
