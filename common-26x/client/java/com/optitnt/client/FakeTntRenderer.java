package com.optitnt.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.optitnt.OptiTntMod;
import com.optitnt.client.compat.ClientVersionCompat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.block.BlockModelRenderState;
import net.minecraft.client.renderer.block.BlockModelResolver;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.TntMinecartRenderer;
import net.minecraft.client.renderer.entity.TntRenderer;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/**
 * Native Minecraft 26.3 Blaze3D/Vulkan/Sodium-compatible fake TNT renderer.
 * Submits all visible sampled virtual TNTs directly into SubmitNodeCollector in one pass
 * with frustum culling, exact vanilla white-flash & pre-explosion swell animations,
 * and zero Entity allocations or shadow passes.
 */
public final class FakeTntRenderer {
	private static final BlockModelRenderState TNT_MODEL_STATE = new BlockModelRenderState();
	private static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();
	private static BlockModelResolver modelResolver;
	private static long lastModelRefreshTime = -1L;
	private static boolean loggedRenderError = false;

	private FakeTntRenderer() {
	}

	public static void invalidateModelCache() {
		TNT_MODEL_STATE.clear();
		modelResolver = null;
	}

	public static void submitAll(PoseStack poseStack, LevelRenderState levelRenderState, SubmitNodeCollector collector) {
		int count = FakeTntClientState.getCount();
		if (count <= 0 || poseStack == null || levelRenderState == null || collector == null) {
			return;
		}

		Minecraft mc = Minecraft.getInstance();
		ClientLevel level = mc.level;
		if (level == null) {
			return;
		}

		try {
			ensureTntModel(mc, levelRenderState.gameTime);
			if (TNT_MODEL_STATE.isEmpty()) {
				return;
			}

			CameraRenderState camera = levelRenderState.cameraRenderState;
			if (camera == null || camera.pos == null) {
				return;
			}
			Vec3 camPos = camera.pos;
			Frustum frustum = camera.cullFrustum;
			float partialTicks = mc.getDeltaTracker().getGameTimeDeltaPartialTick(false);

			double camX = camPos.x;
			double camY = camPos.y;
			double camZ = camPos.z;

			for (int i = 0; i < count; i++) {
				float rx = FakeTntClientState.getInterpX(i, partialTicks);
				float ry = FakeTntClientState.getInterpY(i, partialTicks);
				float rz = FakeTntClientState.getInterpZ(i, partialTicks);

				// Fast frustum culling (zero AABB allocation)
				if (frustum != null && !frustum.pointInFrustum(rx, ry + 0.5, rz)) {
					continue;
				}

				float fuseRemaining = FakeTntClientState.getInterpFuse(i, partialTicks);
				boolean isLit = (int) (fuseRemaining / 5.0F) % 2 == 0;

				LIGHT_POS.set(rx, ry + 0.5, rz);
				int packedLight = ClientVersionCompat.getPackedBlockLight(level, LIGHT_POS, isLit);

				poseStack.pushPose();
				poseStack.translate(rx - camX, ry - camY + 0.5, rz - camZ);

				if (fuseRemaining < 10.0F) {
					float t = Mth.clamp(1.0F - fuseRemaining / 10.0F, 0.0F, 1.0F);
					t *= t;
					t *= t;
					float scale = 1.0F + t * 0.3F;
					poseStack.scale(scale, scale, scale);
				}

				ClientVersionCompat.rotateY(poseStack, -90.0F);
				poseStack.translate(-0.5F, -0.5F, 0.5F);
				ClientVersionCompat.rotateY(poseStack, 90.0F);

				TntMinecartRenderer.submitWhiteSolidBlock(
						TNT_MODEL_STATE,
						poseStack,
						collector,
						packedLight,
						isLit,
						0
				);

				poseStack.popPose();
			}
		} catch (Throwable t) {
			if (!loggedRenderError) {
				loggedRenderError = true;
				OptiTntMod.LOGGER.warn("OptiTNT FakeTntRenderer caught compatibility error (skipping frame safely): {}", t.toString());
			}
		}
	}

	private static void ensureTntModel(Minecraft mc, long gameTime) {
		if (modelResolver == null) {
			modelResolver = new BlockModelResolver(mc.getModelManager());
		}
		// Lazily initialize or refresh if model was cleared (e.g. resource pack reload)
		if (TNT_MODEL_STATE.isEmpty() || lastModelRefreshTime == -1L || (gameTime - lastModelRefreshTime) > 200L) {
			modelResolver.update(TNT_MODEL_STATE, Blocks.TNT.defaultBlockState(), TntRenderer.BLOCK_DISPLAY_CONTEXT);
			lastModelRefreshTime = gameTime;
		}
	}
}
