package com.optitnt.network;

import com.optitnt.compat.VersionCompat;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/**
 * Compact S2C payload carrying a sampled subset of active virtual TNTs for smooth client-side fake rendering.
 * Each visual TNT takes 27 bytes (3 floats pos, 3 floats vel, 1 short fuse, 1 byte flags).
 */
public record FakeTntSyncPayload(
		int totalVirtualCount,
		int count,
		float[] x,
		float[] y,
		float[] z,
		float[] vx,
		float[] vy,
		float[] vz,
		short[] fuse,
		byte[] flags
) implements CustomPacketPayload {

	public static final byte FLAG_ON_GROUND = 1;

	public static final Type<FakeTntSyncPayload> TYPE =
			VersionCompat.createPayloadType("fake_tnt_sync");

	public static final StreamCodec<RegistryFriendlyByteBuf, FakeTntSyncPayload> STREAM_CODEC =
			CustomPacketPayload.codec(FakeTntSyncPayload::write, FakeTntSyncPayload::read);

	private static final int MAX_WIRE_COUNT = 2048;

	public static FakeTntSyncPayload empty() {
		return new FakeTntSyncPayload(0, 0, new float[0], new float[0], new float[0],
				new float[0], new float[0], new float[0], new short[0], new byte[0]);
	}

	private void write(RegistryFriendlyByteBuf buf) {
		buf.writeVarInt(totalVirtualCount);
		int clamped = Math.min(count, MAX_WIRE_COUNT);
		buf.writeVarInt(clamped);
		for (int i = 0; i < clamped; i++) {
			buf.writeFloat(x[i]);
			buf.writeFloat(y[i]);
			buf.writeFloat(z[i]);
			buf.writeFloat(vx[i]);
			buf.writeFloat(vy[i]);
			buf.writeFloat(vz[i]);
			buf.writeShort(fuse[i]);
			buf.writeByte(flags[i]);
		}
	}

	private static FakeTntSyncPayload read(RegistryFriendlyByteBuf buf) {
		int total = buf.readVarInt();
		int count = Math.clamp(buf.readVarInt(), 0, MAX_WIRE_COUNT);
		float[] x = new float[count];
		float[] y = new float[count];
		float[] z = new float[count];
		float[] vx = new float[count];
		float[] vy = new float[count];
		float[] vz = new float[count];
		short[] fuse = new short[count];
		byte[] flags = new byte[count];
		for (int i = 0; i < count; i++) {
			x[i] = buf.readFloat();
			y[i] = buf.readFloat();
			z[i] = buf.readFloat();
			vx[i] = buf.readFloat();
			vy[i] = buf.readFloat();
			vz[i] = buf.readFloat();
			fuse[i] = buf.readShort();
			flags[i] = buf.readByte();
		}
		return new FakeTntSyncPayload(total, count, x, y, z, vx, vy, vz, fuse, flags);
	}

	@Override
	public Type<? extends CustomPacketPayload> type() {
		return TYPE;
	}
}
