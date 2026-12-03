package com.optitnt.network;

import com.optitnt.compat.VersionCompat;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Compact S2C batch payload carrying explosion cluster bursts for rich, FPS-aware client-side
 * particle rendering (replaces hundreds of individual vanilla particle packets with 1 tiny packet).
 */
public record ExplosionEffectsPayload(
		int count,
		float[] x,
		float[] y,
		float[] z,
		float[] power,
		short[] mergedCount
) implements CustomPacketPayload {

	public static final Type<ExplosionEffectsPayload> TYPE =
			VersionCompat.createPayloadType("explosion_effects");

	public static final StreamCodec<RegistryFriendlyByteBuf, ExplosionEffectsPayload> STREAM_CODEC =
			CustomPacketPayload.codec(ExplosionEffectsPayload::write, ExplosionEffectsPayload::read);

	public static final int MAX_CLUSTERS_PER_PACKET = 96;

	private void write(RegistryFriendlyByteBuf buf) {
		int clamped = Math.min(count, MAX_CLUSTERS_PER_PACKET);
		buf.writeVarInt(clamped);
		for (int i = 0; i < clamped; i++) {
			buf.writeFloat(x[i]);
			buf.writeFloat(y[i]);
			buf.writeFloat(z[i]);
			buf.writeFloat(power[i]);
			buf.writeShort(mergedCount[i]);
		}
	}

	private static ExplosionEffectsPayload read(RegistryFriendlyByteBuf buf) {
		int count = Math.clamp(buf.readVarInt(), 0, MAX_CLUSTERS_PER_PACKET);
		float[] x = new float[count];
		float[] y = new float[count];
		float[] z = new float[count];
		float[] power = new float[count];
		short[] merged = new short[count];
		for (int i = 0; i < count; i++) {
			x[i] = buf.readFloat();
			y[i] = buf.readFloat();
			z[i] = buf.readFloat();
			power[i] = buf.readFloat();
			merged[i] = buf.readShort();
		}
		return new ExplosionEffectsPayload(count, x, y, z, power, merged);
	}

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
