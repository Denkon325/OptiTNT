package com.optitnt.mixin;

import com.optitnt.config.OptiTntConfig;
import com.optitnt.explosion.VanillaExplosionOptimizer;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;

/**
 * Tier 0 Optimization for MC 1.21.1: Replaces Explosion.explode()'s raycast step with
 * VanillaExplosionOptimizer (100% vanilla-identical block destruction & entity knockback/damage),
 * automatically skipped by OptiTntMixinPlugin when Lithium is installed and skipping custom subclasses.
 */
@Mixin(value = Explosion.class, priority = 1100)
public abstract class ExplosionMixin {
	@Shadow @Final private Level level;
	@Shadow @Final private double x;
	@Shadow @Final private double y;
	@Shadow @Final private double z;
	@Shadow @Final private Entity source;
	@Shadow @Final private float radius;
	@Shadow @Final private DamageSource damageSource;
	@Shadow @Final private ExplosionDamageCalculator damageCalculator;
	@Shadow @Final private ObjectArrayList<BlockPos> toBlow;
	@Shadow @Final private Map<Player, Vec3> hitPlayers;

	@Inject(method = "explode", at = @At("HEAD"), cancellable = true, require = 0)
	private void optitnt$optimizeVanillaExplode(CallbackInfo ci) {
		if (((Object) this).getClass() != Explosion.class || !(this.level instanceof ServerLevel serverLevel)) {
			return;
		}
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled || !cfg.optimizeVanillaExplosions) {
			return;
		}

		Vec3 origin = new Vec3(this.x, this.y, this.z);
		List<BlockPos> optimized = VanillaExplosionOptimizer.calculateExplodedPositions(
				(Explosion) (Object) this,
				serverLevel,
				origin,
				this.radius,
				this.damageCalculator
		);
		if (optimized == null) {
			return;
		}

		this.level.gameEvent(this.source, GameEvent.EXPLODE, origin);
		this.toBlow.addAll(optimized);

		float diameter = this.radius * 2.0F;
		int minX = Mth.floor(this.x - diameter - 1.0);
		int maxX = Mth.floor(this.x + diameter + 1.0);
		int minY = Mth.floor(this.y - diameter - 1.0);
		int maxY = Mth.floor(this.y + diameter + 1.0);
		int minZ = Mth.floor(this.z - diameter - 1.0);
		int maxZ = Mth.floor(this.z + diameter + 1.0);
		List<Entity> entities = this.level.getEntities(this.source, new AABB(minX, minY, minZ, maxX, maxY, maxZ));

		for (Entity entity : entities) {
			if (entity.ignoreExplosion((Explosion) (Object) this)) {
				continue;
			}
			double distRatio = Math.sqrt(entity.distanceToSqr(origin)) / (double) diameter;
			if (distRatio <= 1.0) {
				double dx = entity.getX() - this.x;
				double dy = (entity instanceof PrimedTnt ? entity.getY() : entity.getEyeY()) - this.y;
				double dz = entity.getZ() - this.z;
				double len = Math.sqrt(dx * dx + dy * dy + dz * dz);
				if (len == 0.0) {
					continue;
				}
				dx /= len;
				dy /= len;
				dz /= len;

				if (this.damageCalculator.shouldDamageEntity((Explosion) (Object) this, entity)) {
					entity.hurt(this.damageSource, this.damageCalculator.getEntityDamageAmount((Explosion) (Object) this, entity));
				}

				double knockback = (1.0 - distRatio)
						* (double) Explosion.getSeenPercent(origin, entity)
						* (double) this.damageCalculator.getKnockbackMultiplier(entity);
				double adjustedKnockback;
				if (entity instanceof LivingEntity living) {
					adjustedKnockback = knockback * (1.0 - living.getAttributeValue(Attributes.EXPLOSION_KNOCKBACK_RESISTANCE));
				} else {
					adjustedKnockback = knockback;
				}

				Vec3 impulse = new Vec3(dx * adjustedKnockback, dy * adjustedKnockback, dz * adjustedKnockback);
				entity.setDeltaMovement(entity.getDeltaMovement().add(impulse));
				if (entity instanceof Player player && !player.isSpectator()
						&& (!player.isCreative() || !player.getAbilities().flying)) {
					this.hitPlayers.put(player, impulse);
				}
				entity.onExplosionHit(this.source);
			}
		}

		ci.cancel();
	}
}
