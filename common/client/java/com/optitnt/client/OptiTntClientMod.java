package com.optitnt.client;

import com.optitnt.OptiTntMod;
import com.optitnt.client.compat.ClientVersionCompat;
import com.optitnt.network.ExplosionEffectsPayload;
import com.optitnt.network.FakeTntSyncPayload;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

public class OptiTntClientMod implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		ClientVersionCompat.onClientInit();

		ClientPlayNetworking.registerGlobalReceiver(FakeTntSyncPayload.TYPE, (payload, context) ->
				context.client().execute(() -> FakeTntClientState.applySync(payload)));

		ClientPlayNetworking.registerGlobalReceiver(ExplosionEffectsPayload.TYPE, (payload, context) ->
				context.client().execute(() -> SmartParticleManager.handleExplosionEffects(payload)));

		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			if (client.level != null && !client.isPaused()) {
				SmartParticleManager.tickClient();
				FakeTntClientState.tickClient(client.level);
			}
		});

		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
			FakeTntClientState.clear();
			SmartParticleManager.clear();
			ClientVersionCompat.invalidateRendererCache();
		});

		OptiTntMod.LOGGER.info("OptiTNT client loaded");
	}
}
