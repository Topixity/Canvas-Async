package io.canvasmc.canvas.network;

import net.minecraft.network.protocol.Packet;
import org.jspecify.annotations.Nullable;

/**
 * A packet of which the same instance is often sent to many players one after the other, for example a sound or a block change. It remembers its bytes on
 * the wire until the end of the tick, so that only the first connection has to encode it.
 * <p>
 * Only for packets which are the same for everybody who gets them.
 */
public interface ReusedPacket {

    /**
     * Can be called by any event loop. Two may do the same work once, both results are equal.
     */
    @Nullable Frame canvas$getFrame();

    void canvas$setFrame(Frame frame);

    /**
     * The fields are final, another thread never sees an incomplete one.
     *
     * @param packet    the packet these are the bytes of
     * @param token     of the {@link RegionPacketLog} the bytes were made for
     * @param threshold of the connections which can use them
     * @param bytes     must not be modified, or null if the packet has to pass the pipeline
     */
    record Frame(Packet<?> packet, Object token, int threshold, byte @Nullable [] bytes) {
    }
}
