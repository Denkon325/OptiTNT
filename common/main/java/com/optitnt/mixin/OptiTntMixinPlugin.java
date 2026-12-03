package com.optitnt.mixin;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/**
 * Dynamic Mixin Compatibility Plugin:
 * Automatically skips OptiTNT's Tier-0 ServerExplosionMixin when Lithium is installed so
 * Lithium's own highly-optimized explosion raycaster & air-skipper run completely untouched
 * with zero duplicate mixin hooks, while OptiTNT's mass TNT engine stays 100% active.
 */
public final class OptiTntMixinPlugin implements IMixinConfigPlugin {
	private static final Logger LOGGER = LoggerFactory.getLogger("OptiTNT/MixinCompat");
	private boolean lithiumPresent;

	@Override
	public void onLoad(String mixinPackage) {
		this.lithiumPresent = FabricLoader.getInstance().isModLoaded("lithium");
	}

	@Override
	public String getRefMapperConfig() {
		return null;
	}

	@Override
	public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
		if (lithiumPresent && (mixinClassName.endsWith(".ServerExplosionMixin") || mixinClassName.endsWith(".ExplosionMixin"))) {
			LOGGER.info("Detected Lithium: deferring Tier-0 explosion raycast to Lithium (OptiTNT mass TNT engine remains active).");
			return false;
		}
		return true;
	}

	@Override
	public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {
	}

	@Override
	public List<String> getMixins() {
		return null;
	}

	@Override
	public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}

	@Override
	public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {
	}
}
