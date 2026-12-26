package io.canvasmc.canvas.network;

import org.jspecify.annotations.Nullable;

/**
 * A packet of which the same instance is sent to several players, and which remembers its encoded form.
 * <p>
 * The arrays must not be modified by anyone. They are written by whichever event loop needs them first; two may do the same work once, both
 * results are equal. A packet which is not shared returns {@code null} and ignores the setters.
 */
public interface SharedBody {

    /**
     * The uncompressed body, including the packet id
     */
    byte @Nullable [] canvas$encodedBody();

    void canvas$setEncodedBody(byte[] body);

    /**
     * The compressed body, without the uncompressed length in front of it
     */
    byte @Nullable [] canvas$compressedBody();

    /**
     * The length of the body the compressed one was made from. Valid if {@link #canvas$compressedBody()} was not null.
     */
    int canvas$uncompressedLength();

    void canvas$setCompressedBody(byte[] compressed, int uncompressedLength);
}
