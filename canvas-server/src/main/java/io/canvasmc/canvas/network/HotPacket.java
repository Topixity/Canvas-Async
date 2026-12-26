package io.canvasmc.canvas.network;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;

/**
 * Implemented by the few packets that make up nearly all of the traffic when many players are close to each other. They write their fields
 * directly into an array. The regular way for these 5 to 45 bytes is a chain of codecs, which checks and moves the buffer for every single value.
 */
public interface HotPacket {

    /** Enough for the id and the fields of every implementation. */
    int MAX_SIZE = 64;

    /**
     * Writes the same bytes as the codec of the packet.
     *
     * @return the offset behind the last byte, or a negative value if this packet needs the codec
     */
    int canvas$write(byte[] target, int offset);

    VarHandle SHORT = MethodHandles.byteArrayViewVarHandle(short[].class, ByteOrder.BIG_ENDIAN);
    VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    static int writeVarInt(final byte[] target, int offset, int value) {
        while ((value & ~0x7F) != 0) {
            target[offset++] = (byte)(value & 0x7F | 0x80);
            value >>>= 7;
        }
        target[offset++] = (byte)value;
        return offset;
    }

    static int writeShort(final byte[] target, final int offset, final short value) {
        SHORT.set(target, offset, value);
        return offset + 2;
    }

    static int writeInt(final byte[] target, final int offset, final int value) {
        INT.set(target, offset, value);
        return offset + 4;
    }

    static int writeFloat(final byte[] target, final int offset, final float value) {
        return writeInt(target, offset, Float.floatToRawIntBits(value));
    }

    static int writeDouble(final byte[] target, final int offset, final double value) {
        LONG.set(target, offset, Double.doubleToRawLongBits(value));
        return offset + 8;
    }

    /** Same as {@link net.minecraft.network.LpVec3#write}. */
    static int writeLowPrecision(final byte[] target, int offset, final Vec3 value) {
        final double x = sanitize(value.x);
        final double y = sanitize(value.y);
        final double z = sanitize(value.z);
        final double chessboardLength = Mth.absMax(x, Mth.absMax(y, z));
        if (chessboardLength < net.minecraft.network.LpVec3.ABS_MIN_VALUE) {
            target[offset++] = 0;
            return offset;
        }
        final long scale = Mth.ceilLong(chessboardLength);
        final boolean partial = (scale & 3L) != scale;
        final long markers = partial ? scale & 3L | 4L : scale;
        final long packed = markers | pack(x / scale) << 3 | pack(y / scale) << 18 | pack(z / scale) << 33;
        target[offset++] = (byte)packed;
        target[offset++] = (byte)(packed >> 8);
        offset = writeInt(target, offset, (int)(packed >> 16));
        return partial ? writeVarInt(target, offset, (int)(scale >> 2)) : offset;
    }

    private static double sanitize(final double value) {
        return Double.isNaN(value) ? 0.0 : Math.clamp(value, -net.minecraft.network.LpVec3.ABS_MAX_VALUE, net.minecraft.network.LpVec3.ABS_MAX_VALUE);
    }

    private static long pack(final double value) {
        return Math.round((value * 0.5 + 0.5) * 32766.0);
    }
}
