package com.optitnt.mixin;

import com.optitnt.tnt.TntBlockHooks;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.TntBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = TntBlock.class, priority = 1100)
public abstract class TntBlockMixin {

	@Inject(
			method = "prime(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/world/item/ItemStack;)Z",
			at = @At(value = "NEW", target = "net/minecraft/world/entity/item/PrimedTnt"),
			cancellable = true,
			require = 0
	)
	private static void optitnt$onPrimeTnt(Level level, BlockPos pos, LivingEntity igniter, ItemStack tool,
	                                       CallbackInfoReturnable<Boolean> cir) {
		if (TntBlockHooks.handlePrime(level, pos, igniter)) {
			cir.setReturnValue(true);
		}
	}

	@Inject(method = "wasExploded", at = @At("HEAD"), cancellable = true, require = 0)
	private void optitnt$onWasExploded(ServerLevel level, BlockPos pos, Explosion explosion, CallbackInfo ci) {
		if (TntBlockHooks.handleWasExploded(this, level, pos, explosion)) {
			ci.cancel();
		}
	}
}
