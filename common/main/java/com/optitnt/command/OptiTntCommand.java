package com.optitnt.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.optitnt.compat.VersionCompat;
import com.optitnt.config.OptiTntConfig;
import com.optitnt.tnt.VirtualTntManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Blocks;

/**
 * Utility and benchmark command:
 *   /optitnt status                     - Live virtual TNT count, CPU time, pending sync queues
 *   /optitnt mode <accurate|advanced|fast> - Switch explosion calculation mode
 *   /optitnt cube <size>                - Places a size^3 cube of TNT ahead of the player
 *   /optitnt relight [radiusChunks]     - Repairs lighting in loaded chunks around the caller
 *   /optitnt bench <size> <optitnt|vanilla> - Runs an A/B TNT cube benchmark
 *   /optitnt clear                      - Clears all active virtual TNTs and pending queues
 *   /optitnt toggle                     - Toggles OptiTNT on/off
 *   /optitnt reload                     - Reloads config/optitnt.json
 */
public final class OptiTntCommand {
	private OptiTntCommand() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("optitnt")
				.requires(VersionCompat::hasGamemasterPermission)
				.then(Commands.literal("status")
						.executes(ctx -> {
							CommandSourceStack src = ctx.getSource();
							ServerLevel level = src.getLevel();
							VirtualTntManager mgr = VirtualTntManager.get(level);
							OptiTntConfig cfg = OptiTntConfig.get();

							String msg = String.format(
									"[OptiTNT] Enabled: %s | Engine: %s | Mode: %s | Virtual TNT: %d | Last tick: %.2f ms (det=%d, blocks=%d) | Pending syncs: %d | All-time: %d dets, %d blocks",
									cfg.enabled,
									cfg.simulationMode,
									mgr.isMassModeActive() ? "MASS" : "OPTIMIZED_VANILLA",
									mgr.getVirtualTntCount(),
									mgr.getLastTickCpuMs(),
									mgr.getLastTickDetonations(),
									mgr.getLastTickBlocksDestroyed(),
									mgr.getChunkApplicator().getPendingSectionSyncCount(),
									mgr.getTotalDetonationsAllTime(),
									mgr.getTotalBlocksDestroyedAllTime()
							);
							src.sendSuccess(() -> Component.literal(msg), false);
							return 1;
						}))
				.then(Commands.literal("toggle")
						.executes(ctx -> {
							OptiTntConfig cfg = OptiTntConfig.get();
							cfg.enabled = !cfg.enabled;
							OptiTntConfig.save();
							boolean state = cfg.enabled;
							ctx.getSource().sendSuccess(
									() -> Component.literal("[OptiTNT] Mod is now " + (state ? "ENABLED" : "DISABLED")),
									true);
							return 1;
						}))
				.then(Commands.literal("reload")
						.executes(ctx -> {
							OptiTntConfig.load();
							ctx.getSource().sendSuccess(
									() -> Component.literal("[OptiTNT] Reloaded config/optitnt.json"),
									true);
							return 1;
						}))
				.then(Commands.literal("clear")
						.executes(ctx -> {
							ServerLevel level = ctx.getSource().getLevel();
							VirtualTntManager mgr = VirtualTntManager.get(level);
							int cleared = mgr.getVirtualTntCount();
							mgr.clearAll();
							ctx.getSource().sendSuccess(
									() -> Component.literal("[OptiTNT] Cleared " + cleared + " virtual TNTs and pending queues."),
									true);
							return 1;
						}))
				.then(Commands.literal("mode")
						.then(Commands.literal("accurate")
								.executes(ctx -> {
									OptiTntConfig cfg = OptiTntConfig.get();
									cfg.simulationMode = "ACCURATE";
									OptiTntConfig.save();
									ctx.getSource().sendSuccess(
											() -> Component.literal("[OptiTNT] Mode set to accurate (vanilla raycast)"),
											true);
									return 1;
								}))
						.then(Commands.literal("advanced")
								.executes(ctx -> {
									OptiTntConfig cfg = OptiTntConfig.get();
									cfg.simulationMode = "ACCURATE_WAVEFRONT";
									OptiTntConfig.save();
									ctx.getSource().sendSuccess(
											() -> Component.literal("[OptiTNT] Mode set to advanced (wavefront)"),
											true);
									return 1;
								}))
						.then(Commands.literal("fast")
								.executes(ctx -> {
									OptiTntConfig cfg = OptiTntConfig.get();
									cfg.simulationMode = "FAST";
									OptiTntConfig.save();
									ctx.getSource().sendSuccess(
											() -> Component.literal("[OptiTNT] Mode set to fast (simplified)"),
											true);
									return 1;
								})))
				.then(Commands.literal("relight")
						.executes(ctx -> executeRelight(ctx.getSource(), 6))
						.then(Commands.argument("radiusChunks", IntegerArgumentType.integer(1, 16))
								.executes(ctx -> executeRelight(ctx.getSource(), IntegerArgumentType.getInteger(ctx, "radiusChunks")))))
				.then(Commands.literal("bench")
						.then(Commands.argument("size", IntegerArgumentType.integer(2, 100))
								.then(Commands.literal("optitnt")
										.executes(ctx -> {
											int size = IntegerArgumentType.getInteger(ctx, "size");
											BlockPos center = BlockPos.containing(ctx.getSource().getPosition());
											TntBenchmarkRunner.start(ctx.getSource(), size, true, center);
											return 1;
										}))
								.then(Commands.literal("vanilla")
										.executes(ctx -> {
											int size = IntegerArgumentType.getInteger(ctx, "size");
											BlockPos center = BlockPos.containing(ctx.getSource().getPosition());
											TntBenchmarkRunner.start(ctx.getSource(), size, false, center);
											return 1;
										}))))
				.then(Commands.literal("cube")
						.then(Commands.argument("size", IntegerArgumentType.integer(2, 100))
								.executes(ctx -> {
									CommandSourceStack src = ctx.getSource();
									int size = IntegerArgumentType.getInteger(ctx, "size");
									ServerLevel level = src.getLevel();
									BlockPos base = BlockPos.containing(src.getPosition()).offset(4, 0, -(size / 2));

									long start = System.nanoTime();
									VirtualTntManager.get(level).getChunkApplicator()
											.fastFillCube(base, size, Blocks.TNT.defaultBlockState());
									double ms = (System.nanoTime() - start) / 1_000_000.0;
									int total = size * size * size;

									src.sendSuccess(
											() -> Component.literal(String.format(
													"[OptiTNT] Placed %dx%dx%d TNT cube (%d blocks) at %s in %.2f ms.",
													size, size, size, total, base.toShortString(), ms)),
											true);
									return 1;
								})))
		);
	}

	private static int executeRelight(CommandSourceStack src, int radiusChunks) {
		ServerLevel level = src.getLevel();
		BlockPos center = BlockPos.containing(src.getPosition());
		long start = System.nanoTime();
		int chunks = VirtualTntManager.get(level).getChunkApplicator().relightArea(center, radiusChunks);
		double ms = (System.nanoTime() - start) / 1_000_000.0;
		src.sendSuccess(
				() -> Component.literal(String.format(
						"[OptiTNT] Relit %d chunks (radius %d) around %s in %.2f ms.",
						chunks, radiusChunks, center.toShortString(), ms)),
				true);
		return chunks;
	}
}
