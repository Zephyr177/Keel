package dev.keel.netty;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.QuicServer;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.ByteToMessageDecoder;
import io.netty.handler.codec.MessageToByteEncoder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Loopback tests for platform-supplied FrameCipher instances and TCP upgrade helpers. */
@Timeout(20)
class QuicFrameCipherTest {
    @BeforeAll
    static void load() {
        assertTrue(NativeLibrary.load(NativeLibrary.defaultCacheDir()), () -> "load failed: " + NativeLibrary.failure());
    }

    private static FrameCipher frameCipher(Cipher cipher) {
        return (data, offset, length) -> {
            int position = data.position();
            int limit = data.limit();
            ByteBuffer slice = data.duplicate();
            slice.position(offset);
            slice.limit(offset + length);
            byte[] input = new byte[length];
            byte[] output = new byte[length];
            slice.get(input);
            int n;
            try {
                n = cipher.update(input, 0, length, output, 0);
            } catch (javax.crypto.ShortBufferException e) {
                throw new IllegalStateException(e);
            }
            assertEquals(length, n);
            slice.clear();
            slice.put(output);
            assertEquals(position, data.position(), "position must remain unchanged");
            assertEquals(limit, data.limit(), "limit must remain unchanged");
        };
    }

    @Test
    void quicCarriesEncryptedSessionFramesWithInboundAndOutboundCiphers() throws Exception {
        InetAddress host = InetAddress.getLoopbackAddress();
        byte[] key = new byte[16];
        new Random(42).nextBytes(key);
        byte[] ivA = new byte[16];
        byte[] ivB = new byte[16];
        new Random(99).nextBytes(ivA);
        new Random(100).nextBytes(ivB);

        NioEventLoopGroup serverLoops = new NioEventLoopGroup(1);
        NioEventLoopGroup clientLoops = new NioEventLoopGroup(1);
        CompletableFuture<byte[]> echoed = new CompletableFuture<>();
        List<Byte> receivedAtServer = new ArrayList<>();
        List<Byte> receivedAtClient = new ArrayList<>();
        int expectedLength = 120_345;

        try (QuicServer server = QuicServer.bind(host, 0, "cubic",
                QuicChannel.acceptor(serverLoops, new InetSocketAddress(host, 0),
                        new ChannelInitializer<Channel>() {
                            @Override protected void initChannel(Channel channel) {
                                QuicChannel quic = (QuicChannel) channel;
                                try {
                                    Cipher dec = Cipher.getInstance("AES/CFB8/NoPadding");
                                    Cipher enc = Cipher.getInstance("AES/CFB8/NoPadding");
                                    dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(ivA));
                                    enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(ivB));
                                    quic.enableInboundEncryption(frameCipher(dec));
                                    quic.enableOutboundEncryption(frameCipher(enc));
                                } catch (Exception e) {
                                    throw new RuntimeException(e);
                                }
                                channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                                    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                                        byte[] bytes = new byte[msg.readableBytes()];
                                        msg.getBytes(msg.readerIndex(), bytes);
                                        synchronized (receivedAtServer) {
                                            for (byte b : bytes) receivedAtServer.add(b);
                                        }
                                        ctx.writeAndFlush(msg.retainedDuplicate());
                                    }
                                });
                            }
                        }, KeelConfig.DEFAULTS))) {

            Bootstrap bootstrap = new Bootstrap().group(clientLoops).channel(NioSocketChannel.class)
                    .handler(new ChannelInitializer<Channel>() {
                        @Override protected void initChannel(Channel channel) {
                            QuicChannel quic = (QuicChannel) channel;
                            try {
                                Cipher dec = Cipher.getInstance("AES/CFB8/NoPadding");
                                Cipher enc = Cipher.getInstance("AES/CFB8/NoPadding");
                                dec.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(ivB));
                                enc.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(ivA));
                                quic.enableEncryption(frameCipher(dec), frameCipher(enc));
                            } catch (Exception e) {
                                throw new RuntimeException(e);
                            }
                            channel.pipeline().addLast(new SimpleChannelInboundHandler<ByteBuf>() {
                                @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
                                    byte[] bytes = new byte[msg.readableBytes()];
                                    msg.getBytes(msg.readerIndex(), bytes);
                                    synchronized (receivedAtClient) {
                                        for (byte b : bytes) receivedAtClient.add(b);
                                        if (receivedAtClient.size() >= expectedLength) {
                                            byte[] all = new byte[receivedAtClient.size()];
                                            for (int i = 0; i < all.length; i++) all[i] = receivedAtClient.get(i);
                                            echoed.complete(all);
                                        }
                                    }
                                }
                            });
                        }
                    });

            ChannelFuture connected = FallbackConnector.connect(bootstrap, host, server.port(), KeelConfig.DEFAULTS);
            Channel client = connected.sync().channel();
            try {
                byte[] plaintext = new byte[expectedLength];
                new Random(7).nextBytes(plaintext);
                int offset = 0;
                int[] sizes = {13, 500, 8191, 32768, 4096};
                int step = 0;
                while (offset < plaintext.length) {
                    int n = Math.min(sizes[step++ % sizes.length], plaintext.length - offset);
                    ByteBuf buf = client.alloc().directBuffer(n);
                    buf.writeBytes(plaintext, offset, n);
                    client.writeAndFlush(buf);
                    offset += n;
                }
                byte[] reply = echoed.get(15, TimeUnit.SECONDS);
                assertArrayEquals(plaintext, reply);
                assertEquals(expectedLength, receivedAtServer.size());
                assertTrue(client.isActive());
            } finally {
                client.close().syncUninterruptibly();
            }
        } finally {
            serverLoops.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
            clientLoops.shutdownGracefully(0, 3, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test
    void tcpStreamInstalledAndTcpLoginAbortKeepVanillaPipelineIntact() {
        EmbeddedChannel channel = new EmbeddedChannel();
        channel.pipeline().addLast("splitter", new ByteToMessageDecoder() {
            @Override protected void decode(ChannelHandlerContext ctx, ByteBuf in, List<Object> out) {
                out.add(in.readRetainedSlice(in.readableBytes()));
            }
        });
        channel.pipeline().addLast("prepender", new MessageToByteEncoder<ByteBuf>() {
            @Override protected void encode(ChannelHandlerContext ctx, ByteBuf msg, ByteBuf out) {
                out.writeBytes(msg);
            }
        });

        assertFalse(TcpStream.installed(channel));
        assertTrue(TcpLogin.enabled(channel, KeelConfig.DEFAULTS));
        TcpLogin.listen(channel, KeelConfig.DEFAULTS);
        assertNotNull(channel.pipeline().get("keel_tcp_login"));
        channel.pipeline().remove("keel_tcp_login");

        CompletableFuture<Void> future = TcpLogin.query(channel, KeelConfig.DEFAULTS);
        channel.runPendingTasks();
        assertNotNull(channel.pipeline().get("keel_tcp_login"));
        TcpLogin.abort(channel, future);
        channel.runPendingTasks();
        assertTrue(future.isDone(), "abort completes the pending query future");
        assertNull(channel.pipeline().get("keel_tcp_login"), "abort removes the login query handler");

        channel.pipeline().addAfter("splitter", "compress", new ChannelInboundHandlerAdapter() {});
        CompletableFuture<Void> skipped = TcpLogin.query(channel, KeelConfig.DEFAULTS);
        channel.runPendingTasks();
        assertTrue(skipped.isDone());
        assertNull(channel.pipeline().get("keel_tcp_login"));
        channel.finishAndReleaseAll();
    }
}
