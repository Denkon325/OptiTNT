package com.optitnt.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.optitnt.OptiTntMod;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.Vec3;

import java.util.function.Predicate;

/**
 * Version adapter for Minecraft 1.21.1 (obfuscated/Intermediary release).
 */
public final class VersionCompat {
	public static final int DEFAULT_FUSE_TIME = 80;

	private VersionCompat() {
	}

	public static String mcVersionTag() {
		return FabricLoader.getInstance().getModContainer("minecraft")
				.map(c -> c.getMetadata().getVersion().getFriendlyString())
				.orElse("1.21.1");
	}

	public static Predicate<CommandSourceStack> gamemasterRequirement() {
		return src -> src.hasPermission(2);
	}

	public static ArgumentType<Integer> integerArg(int min, int max) {
		return IntegerArgumentType.integer(min, max);
	}

	public static int getIntegerArg(CommandContext<?> ctx, String name) {
		return IntegerArgumentType.getInteger(ctx, name);
	}

	public static int getMinY(Level level) {
		return level.getMinBuildHeight();
	}

	public static int getMaxY(Level level) {
		return level.getMaxBuildHeight() - 1;
	}

	public static int getMinSectionY(Level level) {
		return level.getMinSection();
	}

	public static long packChunkPos(int cx, int cz) {
		return ChunkPos.asLong(cx, cz);
	}

	public static int chunkPosX(ChunkPos pos) {
		return pos.x;
	}

	public static int chunkPosZ(ChunkPos pos) {
		return pos.z;
	}

	public static void markChunkUnsaved(LevelChunk chunk) {
		chunk.setUnsaved(true);
	}

	public static boolean sectionHasFluid(LevelChunkSection section) {
		return section.maybeHas(state -> !state.getFluidState().isEmpty());
	}

	public static boolean isTntExplodesEnabled(ServerLevel level) {
		return true;
	}

	public static boolean primeTntBlock(ServerLevel level, BlockPos pos) {
		TntBlock.explode(level, pos);
		return true;
	}

	public static int getRandomShortFuse(RandomSource random) {
		return random.nextInt(DEFAULT_FUSE_TIME / 4) + DEFAULT_FUSE_TIME / 8;
	}

	public static void triggerNeighborChanged(ServerLevel level, BlockPos pos) {
		level.neighborChanged(pos, Blocks.AIR, pos);
	}

	public static void hurtFromExplosion(Entity entity, ServerLevel level, Explosion explosion, float amount) {
		entity.hurt(level.damageSources().explosion(explosion), amount);
	}

	public static void pushFromExplosion(Entity entity, Vec3 delta) {
		entity.setDeltaMovement(entity.getDeltaMovement().add(delta));
		entity.hurtMarked = true;
	}

	public static void sendEntityMotionPacket(ServerPlayer player) {
		player.connection.send(new ClientboundSetEntityMotionPacket(player));
	}

	public static void playExplosionSound(ServerLevel level, double x, double y, double z, float volume, float pitch) {
		level.playSound(null, x, y, z, SoundEvents.GENERIC_EXPLODE.value(), SoundSource.BLOCKS, volume, pitch);
	}

	public static ClientboundLightUpdatePacket createLightUpdatePacket(ChunkPos chunkPos, LevelLightEngine lightEngine) {
		return new ClientboundLightUpdatePacket(chunkPos, lightEngine, null, null);
	}

	public static ClientboundLevelChunkWithLightPacket createChunkWithLightPacket(LevelChunk chunk, LevelLightEngine lightEngine) {
		return new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null);
	}

	public static ExplosionHandle createExplosionHandle(ServerLevel level) {
		return new MutableExplosionHandle(level);
	}

	public static void triggerModdedTntWasExploded(Block block, ServerLevel level, BlockPos pos, Explosion explosion) {
		block.wasExploded(level, pos, explosion);
	}

	public static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> createPayloadType(String path) {
		return new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(OptiTntMod.MOD_ID, path));
	}

	public interface ExplosionHandle {
		void update(double x, double y, double z, float radius);

		Explosion asExplosion();
	}

	private static final class MutableExplosionHandle implements ExplosionHandle {
		private final ServerLevel level;
		private Explosion delegate;

		MutableExplosionHandle(ServerLevel level) {
			this.level = level;
			this.delegate = new Explosion(level, null, 0.0, 0.0, 0.0, 4.0F, false, Explosion.BlockInteraction.DESTROY);
		}

		@Override
		public void update(double x, double y, double z, float radius) {
			this.delegate = new Explosion(level, null, x, y, z, radius, false, Explosion.BlockInteraction.DESTROY);
		}

		@Override
		public Explosion asExplosion() {
			return delegate;
		}
	}
}
