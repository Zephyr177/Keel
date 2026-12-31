package dev.keel.netty;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * A length-preserving transform of Keel wire bytes, such as Minecraft's login ciphers.
 *
 * <p>Implementations must not change the buffer's position or limit. They are called on the
 * channel's event loop, in stream order, for both inbound and outbound bytes.
 */
@FunctionalInterface
public interface FrameCipher {
    /**
     * Transforms {@code length} bytes starting at {@code offset} in place.
     *
     * @param data   a direct buffer whose position and limit must remain unchanged
     * @param offset first byte to transform
     * @param length number of bytes to transform
     * @throws IOException if the transform fails or does not preserve the byte count
     */
    void transform(ByteBuffer data, int offset, int length) throws IOException;
}
