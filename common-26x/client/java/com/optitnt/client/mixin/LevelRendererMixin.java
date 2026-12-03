package com.optitnt.client.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import com.optitnt.client.FakeTntRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks Minecraft 26.3's LevelRenderer.submitEntities() to submit all sampled fake TNTs
 * cleanly into the native Blaze3D SubmitNodeCollector (compatible with OpenGL, Vulkan, Sodium, Iris,
 * ImmediatelyFast, EntityCulling, and MoreCulling).
 */
@Mixin(value = LevelRenderer.class, priority = 1100)
public abstract class LevelRendererMixin {

	@Inject(method = "submitEntities", at = @At("TAIL"), require = 0)
	private void optitnt$submitFakeTnts(PoseStack poseStack, LevelRenderState levelRenderState,
	                                    SubmitNodeCollector submitNodeCollector, CallbackInfo ci) {
		FakeTntRenderer.submitAll(poseStack, levelRenderState, submitNodeCollector);
	}
}
