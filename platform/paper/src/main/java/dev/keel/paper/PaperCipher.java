package dev.keel.paper;

import dev.keel.netty.FrameCipher;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/** Adapts Paper's cipher handlers (VelocityCipher or CrumpleCipher) to Keel's frame boundary. */
final class PaperCipher implements FrameCipher {
    private final Object cipher;
    private final Method process;

    private PaperCipher(Object cipher, Method process) {
        this.cipher = cipher;
        this.process = process;
    }

    static PaperCipher of(ChannelHandler handler) {
        Object cipher = field(handler, "cipher");
        if (cipher == null) {
            throw new IllegalStateException("Cipher handler has no cipher field: " + handler.getClass().getName());
        }
        Method process = null;
        try {
            process = cipher.getClass().getMethod("process", ByteBuf.class);
        } catch (ReflectiveOperationException direct) {
            for (Class<?> type : cipher.getClass().getInterfaces()) {
                try {
                    process = type.getMethod("process", ByteBuf.class);
                    break;
                } catch (ReflectiveOperationException ignored) {
                    // Try the next interface.
                }
            }
        }
        if (process == null) {
            throw new IllegalStateException("Unsupported cipher implementation: " + cipher.getClass().getName());
        }
        process.setAccessible(true);
        return new PaperCipher(cipher, process);
    }

    @Override
    public void transform(ByteBuffer data, int offset, int length) throws IOException {
        ByteBuf buffer = Unpooled.directBuffer(length, length);
        try {
            buffer.writeBytes(data.slice(offset, length));
            process.invoke(cipher, buffer);
            if (buffer.readableBytes() != length) {
                throw new IOException("Cipher changed the stream length");
            }
            buffer.readBytes(data.slice(offset, length));
        } catch (ReflectiveOperationException error) {
            throw new IOException("Cipher transform failed", error);
        } finally {
            buffer.release();
        }
    }

    private static Object field(Object target, String name) {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                return field.get(target);
            } catch (NoSuchFieldException ignored) {
                // Search superclasses.
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Could not read cipher", error);
            }
        }
        return null;
    }
}
