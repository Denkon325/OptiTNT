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
 * Tracks active vanilla PrimedTnt entities and absorbs excess entities into VirtualTntManager on MC 1.21.1.
 */
@Mixin(value = PrimedTnt.class, priority = 1100)
public abstract class PrimedTntMixin {
	@Shadow private boolean usedPortal;

	@Inject(method = "tick", at = @At("HEAD"), cancellable = true, require = 0)
	private void optitnt$onTick(CallbackInfo ci) {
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
		if (this.usedPortal
				|| !self.getBlockState().is(Blocks.TNT)
				|| self.isVehicle()
				|| self.isPassenger()
				|| !self.getTags().isEmpty()) {
			return;
		}

		VirtualTntManager manager = VirtualTntManager.get(serverLevel);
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
