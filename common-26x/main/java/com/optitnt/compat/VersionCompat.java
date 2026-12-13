package com.optitnt.compat;

import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.optitnt.OptiTntMod;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.TntBlock;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.phys.Vec3;

import java.util.function.Predicate;

/**
 * Version adapter for Minecraft 26.x (un-obfuscated / Mojang-mapped runtime).
 */
public final class VersionCompat {
	public static final int DEFAULT_FUSE_TIME = 80;

	private VersionCompat() {
	}

	public static String mcVersionTag() {
		return FabricLoader.getInstance().getModContainer("minecraft")
				.map(c -> c.getMetadata().getVersion().getFriendlyString())
				.orElse("26.x");
	}

	public static Predicate<CommandSourceStack> gamemasterRequirement() {
		return Commands.hasPermission(new PermissionCheck.Require(Permissions.COMMANDS_GAMEMASTER));
	}

	public static ArgumentType<Integer> integerArg(int min, int max) {
		return CommandArgumentCompat.integer(min, max);
	}

	public static int getIntegerArg(CommandContext<?> ctx, String name) {
		return CommandArgumentCompat.getInteger(ctx, name);
	}

	public static int getMinY(Level level) {
		return level.getMinY();
	}

	public static int getMaxY(Level level) {
		return level.getMaxY();
	}

	public static int getMinSectionY(Level level) {
		return level.getMinSectionY();
	}

	public static long packChunkPos(int cx, int cz) {
		return ChunkPos.pack(cx, cz);
	}

	public static int chunkPosX(ChunkPos pos) {
		return pos.x();
	}

	public static int chunkPosZ(ChunkPos pos) {
		return pos.z();
	}

	public static void markChunkUnsaved(LevelChunk chunk) {
		chunk.markUnsaved();
	}

	public static boolean sectionHasFluid(LevelChunkSection section) {
		return section.hasFluid();
	}

	public static boolean isTntExplodesEnabled(ServerLevel level) {
		return Boolean.TRUE.equals(level.getGameRules().get(GameRules.TNT_EXPLODES));
	}

	public static boolean primeTntBlock(ServerLevel level, BlockPos pos) {
		return TntBlock.prime(level, pos);
	}

	public static int getRandomShortFuse(RandomSource random) {
		return random.nextInt(DEFAULT_FUSE_TIME / 4) + DEFAULT_FUSE_TIME / 8;
	}

	public static void triggerNeighborChanged(ServerLevel level, BlockPos pos) {
		level.neighborChanged(pos, Blocks.AIR, null);
	}

	public static void hurtFromExplosion(Entity entity, ServerLevel level, Explosion explosion, float amount) {
		entity.hurtServer(level, level.damageSources().explosion(explosion), amount);
	}

	public static void pushFromExplosion(Entity entity, Vec3 delta) {
		entity.push(delta);
		entity.needsSync = true;
	}

	public static void sendEntityMotionPacket(ServerPlayer player) {
		player.connection.send(new ClientboundSetEntityMotionPacket(player.getId(), player.getDeltaMovement()));
	}

	public static void playExplosionSound(ServerLevel level, double x, double y, double z, float volume, float pitch) {
		level.playSound(null, x, y, z, SoundEvents.GENERIC_EXPLODE, SoundSource.BLOCKS, volume, pitch);
	}

	public static ClientboundLightUpdatePacket createLightUpdatePacket(ChunkPos chunkPos, LevelLightEngine lightEngine) {
		return new ClientboundLightUpdatePacket(chunkPos, lightEngine, null, null);
	}

	public static ClientboundLevelChunkWithLightPacket createChunkWithLightPacket(LevelChunk chunk, LevelLightEngine lightEngine) {
		return new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null);
	}

	public static ExplosionHandle createExplosionHandle(ServerLevel level) {
		return new ReusableExplosion(level);
	}

	public static void triggerModdedTntWasExploded(Block block, ServerLevel level, BlockPos pos, Explosion explosion) {
		block.wasExploded(level, pos, explosion);
	}

	public static <T extends CustomPacketPayload> CustomPacketPayload.Type<T> createPayloadType(String path) {
		return new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath(OptiTntMod.MOD_ID, path));
	}

	public interface ExplosionHandle {
		void update(double x, double y, double z, float radius);

		Explosion asExplosion();
	}

	private static final class ReusableExplosion implements ExplosionHandle, Explosion {
		private final ServerLevel level;
		private Vec3 center = Vec3.ZERO;
		private float radius = 4.0F;

		ReusableExplosion(ServerLevel level) {
			this.level = level;
		}

		@Override
		public void update(double x, double y, double z, float radius) {
			this.center = new Vec3(x, y, z);
			this.radius = radius;
		}

		@Override
		public Explosion asExplosion() {
			return this;
		}

		@Override
		public ServerLevel level() {
			return level;
		}

		@Override
		public BlockInteraction getBlockInteraction() {
			return BlockInteraction.DESTROY;
		}

		@Override
		public LivingEntity getIndirectSourceEntity() {
			return null;
		}

		@Override
		public Entity getDirectSourceEntity() {
			return null;
		}

		@Override
		public float radius() {
			return radius;
		}

		@Override
		public Vec3 center() {
			return center;
		}

		@Override
		public boolean canTriggerBlocks() {
			return true;
		}

		@Override
		public boolean shouldAffectBlocklikeEntities() {
			return true;
		}
	}
}
