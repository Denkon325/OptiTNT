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
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerWorldEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class OptiTntMod implements ModInitializer {
	public static final String MOD_ID = "optitnt";
	public static final Logger LOGGER = LoggerFactory.getLogger("OptiTNT");

	@Override
	public void onInitialize() {
		OptiTntConfig.load();

		PayloadTypeRegistry.playS2C().register(
				FakeTntSyncPayload.TYPE,
				FakeTntSyncPayload.STREAM_CODEC
		);
		PayloadTypeRegistry.playS2C().register(
				ExplosionEffectsPayload.TYPE,
				ExplosionEffectsPayload.STREAM_CODEC
		);

		ServerTickEvents.END_WORLD_TICK.register(level -> {
			VirtualTntManager.get(level).tick();
			TntBenchmarkRunner.tick(level);
		});

		ServerLifecycleEvents.BEFORE_SAVE.register((server, flush, force) -> {
			for (var level : server.getAllLevels()) {
				VirtualTntManager.get(level).getChunkApplicator().flushPendingRelightsSynchronously();
			}
		});

		ServerWorldEvents.UNLOAD.register((server, level) -> {
			VirtualTntManager.get(level).getChunkApplicator().flushPendingRelightsSynchronously();
			VirtualTntManager.unload(level);
		});

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				OptiTntCommand.register(dispatcher));

		ModCompat.logDetectedMods();
		LOGGER.info("OptiTNT loaded (MC {})", VersionCompat.mcVersionTag());
	}
}
