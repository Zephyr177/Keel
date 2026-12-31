package dev.keel.paper;

import dev.keel.netty.chunk.ChunkCache;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Unit tests for layout selection, cipher adaptation and the Paper pipeline proxy. */
class PaperSupportTest {
    @Test
    void terrainLayoutFollowsMinecraftVersion() {
        assertEquals(ChunkCache.Format.NBT, PaperLayout.formatFor("1.20.5"));
        assertEquals(ChunkCache.Format.NBT, PaperLayout.formatFor("1.21.1"));
        assertEquals(ChunkCache.Format.NBT, PaperLayout.formatFor("1.21.4"));
        assertEquals(ChunkCache.Format.FIXED_PALETTES, PaperLayout.formatFor("1.21.5"));
        assertEquals(ChunkCache.Format.FIXED_PALETTES, PaperLayout.formatFor("1.21.11"));
        assertEquals(ChunkCache.Format.COMPACT, PaperLayout.formatFor("26.1.1"));
        assertEquals(ChunkCache.Format.COMPACT, PaperLayout.formatFor("26.3"));
        assertEquals(ChunkCache.Format.BLOCK_BIOMES, PaperLayout.formatFor("26.4"));
        assertEquals(ChunkCache.Format.BLOCK_BIOMES, PaperLayout.formatFor("26.4.1"));
        assertEquals(ChunkCache.Format.NBT, PaperLayout.parseTerrain("bad-value", "1.21.1"));
        assertEquals(ChunkCache.Format.COMPACT, PaperLayout.parseTerrain("compact", "1.21.1"));
    }

    public static final class XorCipher {
        private final byte mask;

        XorCipher(byte mask) {
            this.mask = mask;
        }

        public void process(ByteBuf buf) {
            for (int i = buf.readerIndex(); i < buf.writerIndex(); i++) {
                buf.setByte(i, buf.getByte(i) ^ mask);
            }
        }
    }

    private static final class StubCipherHandler extends ChannelInboundHandlerAdapter {
        @SuppressWarnings("unused")
        private final XorCipher cipher;

        StubCipherHandler(XorCipher cipher) {
            this.cipher = cipher;
        }
    }

    @Test
    void paperCipherTransformsSliceInPlaceWithoutChangingPositionOrLimit() throws Exception {
        PaperCipher cipher = PaperCipher.of(new StubCipherHandler(new XorCipher((byte) 0x5A)));
        ByteBuffer buffer = ByteBuffer.allocateDirect(16);
        for (int i = 0; i < 16; i++) buffer.put((byte) i);
        buffer.position(2).limit(14);
        cipher.transform(buffer, 3, 8);
        assertEquals(2, buffer.position());
        assertEquals(14, buffer.limit());
        ByteBuffer all = buffer.duplicate();
        all.clear();
        for (int i = 0; i < 16; i++) {
            byte expected = (byte) (i >= 3 && i < 11 ? (i ^ 0x5A) : i);
            assertEquals(expected, all.get(i), "byte at " + i);
        }
    }

    @Test
    void proxyRedirectsCiphersAroundKeelTcpAndDropsVanillaZlib() {
        Channel real = new io.netty.channel.embedded.EmbeddedChannel();
        try {
            real.pipeline().addLast("splitter", new ChannelInboundHandlerAdapter());
            real.pipeline().addLast("keel_decode", new ChannelInboundHandlerAdapter());
            real.pipeline().addLast("prepender", new ChannelOutboundHandlerAdapter());
            real.pipeline().addLast("keel_encode", new ChannelOutboundHandlerAdapter());
            int originalCount = real.pipeline().names().size();

            Channel proxied = PaperPipelineProxy.wrap(real, null);
            assertSame(proxied.pipeline(), proxied.pipeline().addBefore("splitter", "decrypt", new StubCipherHandler(new XorCipher((byte) 1))));
            assertSame(proxied.pipeline(), proxied.pipeline().addBefore("prepender", "encrypt", new ChannelOutboundHandlerAdapter() {}));

            List<String> names = real.pipeline().names();
            assertTrue(names.indexOf("decrypt") < names.indexOf("keel_decode"), names.toString());
            assertTrue(names.indexOf("encrypt") < names.indexOf("keel_encode"), names.toString());

            assertSame(proxied.pipeline(), proxied.pipeline().addAfter("splitter", "decompress", new ChannelInboundHandlerAdapter()));
            assertSame(proxied.pipeline(), proxied.pipeline().addAfter("prepender", "compress", new ChannelOutboundHandlerAdapter()));
            assertNull(real.pipeline().get("decompress"));
            assertNull(real.pipeline().get("compress"));
            assertEquals(originalCount + 2, names.size(), "only decrypt and encrypt were added");
        } finally {
            real.close();
        }
    }

    @Test
    void proxyLeavesOrdinaryChannelMethodsDelegated() {
        Channel real = new io.netty.channel.embedded.EmbeddedChannel();
        try {
            Channel proxied = PaperPipelineProxy.wrap(real, null);
            assertSame(real.config(), proxied.config());
            assertSame(real.id(), proxied.id());
            assertTrue(proxied.isOpen());
        } finally {
            real.close();
        }
    }
}
