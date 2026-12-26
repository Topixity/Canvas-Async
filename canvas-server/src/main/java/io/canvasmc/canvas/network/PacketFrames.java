package io.canvasmc.canvas.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.Arrays;
import java.util.Set;
import jdk.jfr.FlightRecorder;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockDestructionPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.syncher.EntityDataSerializer;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.network.syncher.SynchedEntityData;
import org.jspecify.annotations.Nullable;

/**
 * The bytes of a packet on the wire, for packets that are the same for everybody who gets them.
 */
final class PacketFrames {

    private static final int MAX_SIZE = 512;

    // Only packets whose bytes do not depend on the receiver. Text is translated for each player, and items can be obfuscated.
    private static final Set<Class<?>> SHARED = Set.of(
        ClientboundMoveEntityPacket.Pos.class, ClientboundMoveEntityPacket.PosRot.class, ClientboundMoveEntityPacket.Rot.class,
        ClientboundEntityPositionSyncPacket.class, ClientboundRotateHeadPacket.class, ClientboundSetEntityMotionPacket.class,
        ClientboundAnimatePacket.class, ClientboundEntityEventPacket.class, ClientboundHurtAnimationPacket.class, ClientboundDamageEventPacket.class,
        ClientboundSetPassengersPacket.class, ClientboundSetEntityLinkPacket.class, ClientboundTakeItemEntityPacket.class,
        ClientboundRemoveEntitiesPacket.class, ClientboundUpdateAttributesPacket.class, ClientboundTrackedWaypointPacket.class,
        ClientboundSoundPacket.class, ClientboundSoundEntityPacket.class, ClientboundBlockUpdatePacket.class, ClientboundSectionBlocksUpdatePacket.class,
        ClientboundBlockDestructionPacket.class, ClientboundLevelEventPacket.class
    );
    private static final Set<EntityDataSerializer<?>> SHARED_DATA = Set.of(
        EntityDataSerializers.BYTE, EntityDataSerializers.INT, EntityDataSerializers.LONG, EntityDataSerializers.FLOAT, EntityDataSerializers.STRING,
        EntityDataSerializers.BOOLEAN, EntityDataSerializers.POSE, EntityDataSerializers.ROTATIONS, EntityDataSerializers.BLOCK_POS,
        EntityDataSerializers.OPTIONAL_BLOCK_POS, EntityDataSerializers.DIRECTION, EntityDataSerializers.OPTIONAL_UNSIGNED_INT
    );

    private PacketFrames() {
    }

    private static boolean isShared(final Packet<?> packet) {
        if (packet instanceof final ClientboundSetEntityDataPacket data) {
            for (final SynchedEntityData.DataValue<?> value : data.packedItems()) {
                if (!SHARED_DATA.contains(value.serializer())) {
                    return false;
                }
            }
            return true;
        }
        return SHARED.contains(packet.getClass());
    }

    /**
     * Whether somebody wants to know about every single packet that is encoded.
     */
    static boolean isObserved() {
        return PacketEncoder.canvas$isDebugEnabled() || FlightRecorder.isInitialized();
    }

    /**
     * Like {@link #encode}, but only once for all receivers. Plugins can keep a packet, change it and send it again. So the bytes are only used for what one
     * region sent in one tick, and only after the end of that tick.
     *
     * @param token of the log the packet was sent with
     */
    static byte @Nullable [] encodeOnce(final PacketEncoder<?> encoder, final Packet<?> packet, final ReusedPacket reused, final int threshold, final Object token) {
        ReusedPacket.Frame frame = reused.canvas$getFrame();
        if (frame == null || frame.token() != token || frame.threshold() != threshold) {
            frame = new ReusedPacket.Frame(packet, token, threshold, encode(encoder, packet, threshold));
            reused.canvas$setFrame(frame);
        } else if (RegionPacketLog.VERIFY && !Arrays.equals(frame.bytes(), encode(encoder, packet, threshold))) {
            RegionPacketLog.LOGGER.error("VERIFY packetLog: {} is encoded differently for another receiver", packet);
        }
        return frame.bytes();
    }

    /**
     * @param threshold the size from which on packets are compressed, or a negative value
     * @return null if the packet has to be encoded for every receiver
     */
    static byte @Nullable [] encode(final PacketEncoder<?> encoder, final Packet<?> packet, final int threshold) {
        if (!isShared(packet)) {
            return null;
        }
        final ByteBuf body = Unpooled.buffer(64);
        try {
            if (!encoder.canvas$encode(packet, body)) {
                return null;
            }
        } catch (final Throwable thrown) {
            return null; // it will fail again in the pipeline of each receiver, which handles that
        }
        final int size = body.readableBytes();
        if (size > MAX_SIZE || (threshold >= 0 && size >= threshold)) {
            return null;
        }
        // same as the compression and the frame encoder
        final int frameSize = threshold >= 0 ? size + 1 : size;
        final byte[] frame = new byte[VarInt.getByteSize(frameSize) + frameSize];
        final ByteBuf out = Unpooled.wrappedBuffer(frame).clear();
        VarInt.write(out, frameSize);
        if (threshold >= 0) {
            out.writeByte(0);
        }
        body.readBytes(frame, out.writerIndex(), size);
        return frame;
    }
}
