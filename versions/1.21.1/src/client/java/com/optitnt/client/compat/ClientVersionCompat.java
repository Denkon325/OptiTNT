package com.optitnt.client.compat;

import com.optitnt.client.FakeTntRenderer;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/**
 * Client-side version adapter for Minecraft 1.21.1.
 */
public final class ClientVersionCompat {
	private ClientVersionCompat() {
	}

	public static Vec3 getCameraPosition(Minecraft mc) {
		return mc.gameRenderer.getMainCamera().getPosition();
	}

	public static double dotCameraForward(Minecraft mc, double dx, double dy, double dz) {
		Vector3f look = mc.gameRenderer.getMainCamera().getLookVector();
		return dx * look.x + dy * look.y + dz * look.z;
	}

	public static void onClientInit() {
		WorldRenderEvents.AFTER_ENTITIES.register(FakeTntRenderer::renderAll);
	}

	public static void invalidateRendererCache() {
	}
}
