package com.optitnt.client;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.optitnt.OptiTntMod;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.block.BlockRenderDispatcher;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.TntMinecartRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Native Minecraft 1.21.1 fake TNT renderer triggered via WorldRenderEvents.AFTER_ENTITIES.
 * Compatible with Sodium, Iris, ImmediatelyFast, EntityCulling, and MoreCulling.
 */
public final class FakeTntRenderer {
	private static final BlockPos.MutableBlockPos LIGHT_POS = new BlockPos.MutableBlockPos();
	private static final BlockState TNT_STATE = Blocks.TNT.defaultBlockState();
	private static boolean loggedRenderError = false;

	private FakeTntRenderer() {
	}

	public static void renderAll(WorldRenderContext context) {
		int count = FakeTntClientState.getCount();
		if (count <= 0) {
			return;
		}

		PoseStack poseStack = context.matrixStack();
		MultiBufferSource consumers = context.consumers();
		ClientLevel level = context.world();
		if (poseStack == null || consumers == null || level == null) {
			return;
		}

		try {
			Minecraft mc = Minecraft.getInstance();
			BlockRenderDispatcher blockRenderer = mc.getBlockRenderer();
			Vec3 camPos = context.camera().getPosition();
			Frustum frustum = context.frustum();
			float partialTicks = context.tickCounter().getGameTimeDeltaPartialTick(false);

			double camX = camPos.x;
			double camY = camPos.y;
			double camZ = camPos.z;

			for (int i = 0; i < count; i++) {
				float rx = FakeTntClientState.getInterpX(i, partialTicks);
				float ry = FakeTntClientState.getInterpY(i, partialTicks);
				float rz = FakeTntClientState.getInterpZ(i, partialTicks);

				if (frustum != null && !frustum.isVisible(new AABB(rx - 0.5, ry, rz - 0.5, rx + 0.5, ry + 1.0, rz + 0.5))) {
					continue;
				}

				float fuseRemaining = FakeTntClientState.getInterpFuse(i, partialTicks);
				boolean isLit = (int) (fuseRemaining / 5.0F) % 2 == 0;

				int packedLight;
				if (isLit) {
					packedLight = LightTexture.FULL_BRIGHT;
				} else {
					LIGHT_POS.set(rx, ry + 0.5, rz);
					packedLight = LevelRenderer.getLightColor(level, LIGHT_POS);
				}

				poseStack.pushPose();
				poseStack.translate(rx - camX, ry - camY + 0.5, rz - camZ);

				if (fuseRemaining < 10.0F) {
					float t = Mth.clamp(1.0F - fuseRemaining / 10.0F, 0.0F, 1.0F);
					t *= t;
					t *= t;
					float scale = 1.0F + t * 0.3F;
					poseStack.scale(scale, scale, scale);
				}

				poseStack.mulPose(Axis.YP.rotationDegrees(-90.0F));
				poseStack.translate(-0.5F, -0.5F, 0.5F);
				poseStack.mulPose(Axis.YP.rotationDegrees(90.0F));

				TntMinecartRenderer.renderWhiteSolidBlock(
						blockRenderer,
						TNT_STATE,
						poseStack,
						consumers,
						packedLight,
						isLit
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
}
