package com.optitnt;

import com.optitnt.command.OptiTntCommand;
import com.optitnt.command.TntBenchmarkRunner;
import com.optitnt.compat.ModCompat;
import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.network.ExplosionEffectsPayload;
import com.optitnt.network.FakeTntSyncPayload;
import com.optitnt.tnt.VirtualTntManager;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class OptiTntMod implements ModInitializer {
	public static final String MOD_ID = "optitnt";
	public static final Logger LOGGER = LoggerFactory.getLogger("OptiTNT");

	@Override
	public void onInitialize() {
		OptiTntConfig.load();

		// Register compact S2C payloads for fake TNT visualization & smart client explosion particles
		PayloadTypeRegistry.clientboundPlay().register(
				FakeTntSyncPayload.TYPE,
				FakeTntSyncPayload.STREAM_CODEC
		);
		PayloadTypeRegistry.clientboundPlay().register(
				ExplosionEffectsPayload.TYPE,
				ExplosionEffectsPayload.STREAM_CODEC
		);

		// Per-level virtual TNT physics, batched explosions, direct chunk sync & client visual sync
		ServerTickEvents.END_LEVEL_TICK.register(level -> {
			VirtualTntManager.get(level).tick();
			TntBenchmarkRunner.tick(level);
		});

		// Flush pending chunk relights synchronously BEFORE chunks serialize to disk (prevents dark craters on rejoin!)
		ServerLifecycleEvents.BEFORE_SAVE.register((server, flush, force) -> {
			for (var level : server.getAllLevels()) {
				VirtualTntManager.get(level).getChunkApplicator().flushPendingRelightsSynchronously();
			}
		});

		// Flush relights and clean up memory when worlds unload
		ServerLevelEvents.UNLOAD.register((server, level) -> {
			VirtualTntManager.get(level).getChunkApplicator().flushPendingRelightsSynchronously();
			VirtualTntManager.unload(level);
		});

		// Register /optitnt utility & benchmark command
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				OptiTntCommand.register(dispatcher));

		ModCompat.logDetectedMods();
		LOGGER.info("OptiTNT loaded (MC {})", VersionCompat.mcVersionTag());
	}
}
