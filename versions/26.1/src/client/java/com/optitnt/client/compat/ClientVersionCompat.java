package com.optitnt.client.compat;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import com.optitnt.client.FakeTntRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ContainerObjectSelectionList;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;

/**
 * Client-side version adapter for Minecraft 26.1 / 26.1.1 / 26.1.2.
 */
public final class ClientVersionCompat {
	private static final int FULL_BRIGHT_LIGHT = 0xF000F0;

	private ClientVersionCompat() {
	}

	public static Vec3 getCameraPosition(Minecraft mc) {
		return mc.gameRenderer.getMainCamera().position();
	}

	public static double dotCameraForward(Minecraft mc, double dx, double dy, double dz) {
		Vector3fc f = mc.gameRenderer.getMainCamera().forwardVector();
		return dx * f.x() + dy * f.y() + dz * f.z();
	}

	public static void setScreen(Minecraft mc, Screen screen) {
		if (mc != null) {
			mc.setScreen(screen);
		}
	}

	public static int getPackedBlockLight(ClientLevel level, BlockPos pos, boolean isLit) {
		return isLit ? FULL_BRIGHT_LIGHT : LevelRenderer.getLightCoords(level, pos);
	}

	public static void rotateY(PoseStack poseStack, float degrees) {
		poseStack.mulPose(Axis.YP.rotationDegrees(degrees));
	}

	public static void onClientInit() {
	}

	public static void invalidateRendererCache() {
		FakeTntRenderer.invalidateModelCache();
	}

	public static void extractWidgetRenderState(AbstractWidget widget, GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
		widget.extractRenderState(graphics, mouseX, mouseY, partialTick);
	}

	public abstract static class CompatListEntry<E extends ContainerObjectSelectionList.Entry<E>>
			extends ContainerObjectSelectionList.Entry<E> {
		@Override
		public final void extractContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick) {
			extractCompatContent(graphics, mouseX, mouseY, hovered, partialTick);
		}

		protected abstract void extractCompatContent(GuiGraphicsExtractor graphics, int mouseX, int mouseY, boolean hovered, float partialTick);
	}
}
