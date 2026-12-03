package com.optitnt.mixin;

import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.tnt.TntClusterRadar;
import com.optitnt.tnt.VirtualTntManager;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.block.Blocks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks active vanilla PrimedTnt entities and seamlessly absorbs excess entities into
 * VirtualTntManager whenever mass mode activates (including TNT spawned via dispensers
 * or vanilla mechanisms).
 *
 * Mod & Datapack Compatibility Guards:
 * - Strictly ignores modded PrimedTnt subclasses (self.getClass() != PrimedTnt.class)
 * - Ignores custom-state / custom-power / portal-modified / tagged / mounted PrimedTnt entities
 */
@Mixin(value = PrimedTnt.class, priority = 1100)
public abstract class PrimedTntMixin {
	@Shadow private float explosionPower;
	@Shadow private boolean usedPortal;

	@Inject(method = "tick", at = @At("HEAD"), cancellable = true, require = 0)
	private void optitnt$onTick(CallbackInfo ci) {
		// Never hijack custom modded PrimedTnt subclasses!
		if (((Object) this).getClass() != PrimedTnt.class) {
			return;
		}
		PrimedTnt self = (PrimedTnt) (Object) this;
		if (!(self.level() instanceof ServerLevel serverLevel)) {
			return;
		}
		OptiTntConfig cfg = OptiTntConfig.get();
		if (!cfg.enabled) {
			return;
		}
		// Never hijack custom-power, custom-blockstate, portal-crossed, mounted, or datapack-tagged TNT entities
		if (this.usedPortal
				|| Math.abs(this.explosionPower - 4.0F) > 0.01F
				|| !self.getBlockState().is(Blocks.TNT)
				|| self.isVehicle()
				|| self.isPassenger()
				|| !self.entityTags().isEmpty()) {
			return;
		}

		VirtualTntManager manager = VirtualTntManager.get(serverLevel);
		// Detect dispenser / water / redstone TNT contraptions on spawn tick so they stay pure Tier-0 Optimized Vanilla
		if (cfg.preserveRedstoneContraptions
				&& !manager.isMassModeActive()
				&& self.getFuse() >= VersionCompat.DEFAULT_FUSE_TIME - 2
				&& TntClusterRadar.isNearWaterOrRedstoneContraption(serverLevel, self.blockPosition())) {
			manager.markContraptionWindow(140);
		}
		manager.onVanillaTntTicked();

		if (manager.shouldAbsorbVanillaTnt()) {
			manager.absorbVanillaTnt(self);
			ci.cancel();
		}
	}
}
