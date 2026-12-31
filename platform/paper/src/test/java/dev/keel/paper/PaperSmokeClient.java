package dev.keel.paper;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.FallbackConnector;
import dev.keel.netty.KeelSession;
import dev.keel.netty.QuicChannel;
import dev.keel.netty.TcpLogin;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.play.PlayCompression;
import dev.keel.netty.TrafficFeed;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.AttributeKey;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Version-independent Keel client probe for Paper/Folia servers.
 *
 * <p>Run inside a Paper/Folia server process with the server jar's codecs available and
 * Keel on the classpath. Usage:
 * {@code PaperSmokeClient <host> <port> <vanilla|tcp|quic> <playerName> [timeoutSeconds] [playSeconds] [mcVersion]}
 */
public final class PaperSmokeClient {
    private static final AttributeKey<Boolean> HELLO_NEXT = AttributeKey.valueOf("keel_smoke_hello");

    public static void main(String[] args) throws Exception {
        String host = args[0];
        int port = Integer.parseInt(args[1]);
        String mode = args[2];
        String name = args[3];
        int timeoutSeconds = args.length > 4 ? Integer.parseInt(args[4]) : 25;
        int playSeconds = args.length > 5 ? Integer.parseInt(args[5]) : 4;
        String mcVersion = args.length > 6 ? args[6] : "1.21.11";
        boolean vanilla = "vanilla".equals(mode);

        if (!vanilla && !NativeLibrary.isAvailable() && !NativeLibrary.load(NativeLibrary.defaultCacheDir())) {
            throw new IllegalStateException("Native library unavailable: " + NativeLibrary.failure());
        }
        KeelConfig config = KeelConfig.DEFAULTS;

        Object handshakeServerbound = staticField("net.minecraft.network.protocol.handshake.HandshakeProtocols", "SERVERBOUND");
        Object loginClientbound = staticField("net.minecraft.network.protocol.login.LoginProtocols", "CLIENTBOUND");
        Object loginServerbound = staticField("net.minecraft.network.protocol.login.LoginProtocols", "SERVERBOUND");
        Object configClientbound = staticField("net.minecraft.network.protocol.configuration.ConfigurationProtocols", "CLIENTBOUND");
        Object configServerbound = staticField("net.minecraft.network.protocol.configuration.ConfigurationProtocols", "SERVERBOUND");

        Constructor<?> decoderCtor = Class.forName("net.minecraft.network.PacketDecoder").getConstructor(
                Class.forName("net.minecraft.network.ProtocolInfo"));
        Constructor<?> encoderCtor = Class.forName("net.minecraft.network.PacketEncoder").getConstructor(
                Class.forName("net.minecraft.network.ProtocolInfo"));
        Constructor<?> prependerCtor = Class.forName("net.minecraft.network.Varint21LengthFieldPrepender").getConstructor();
        Constructor<?> splitterCtor = Class.forName("net.minecraft.network.Varint21FrameDecoder").getConstructor(
                Class.forName("net.minecraft.network.BandwidthDebugMonitor"));

        AtomicLong playBytes = new AtomicLong();
        AtomicLong playPackets = new AtomicLong();
        AtomicLong configPackets = new AtomicLong();
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<Void> reachedPlay = new CompletableFuture<>();
        CompletableFuture<Throwable> failure = new CompletableFuture<>();

        NioEventLoopGroup group = new NioEventLoopGroup(2);
        try {
            ChannelInboundHandlerAdapter tail = new ChannelInboundHandlerAdapter() {
                private boolean inConfig;
                private boolean inPlay;
                private boolean installedKeel;
                private int pendingThreshold = -1;

                @Override
                public void channelActive(ChannelHandlerContext ctx) throws Exception {
                    installKeelIfActive(ctx.channel());
                    super.channelActive(ctx);
                }

                private void installKeelIfActive(Channel ch) {
                    if (installedKeel || !KeelSession.active(ch) || ch.pipeline().get("keel_traffic") != null) return;
                    installedKeel = true;
                    ChunkCache.format(ch, terrainFormat(mcVersion));
                    ChunkCache.install(ch, false, "splitter");
                    PlayCompression.install(ch, false, "splitter");
                    TrafficFeed.install(ch, false);
                }

                @Override
                public void channelRead(ChannelHandlerContext ctx, Object msg) {
                    installKeelIfActive(ctx.channel());
                    if (msg instanceof ByteBuf) {
                        ByteBuf buf = (ByteBuf) msg;
                        playBytes.addAndGet(buf.readableBytes());
                        playPackets.incrementAndGet();
                        buf.release();
                        return;
                    }
                    String path = packetPath(msg);
                    if (seen.size() < 60) seen.add((inPlay ? "play:" : inConfig ? "cfg:" : "login:") + path);
                    try {
                        switch (path) {
                            case "custom_query":
                                if (!inPlay) handleCustomQuery(ctx, msg, inConfig);
                                return;
                            case "custom_payload":
                                return;
                            case "login_compression": {
                                if (KeelSession.active(ctx.channel())) return;
                                int threshold = thresholdOf(msg);
                                installInboundZlib(ctx.channel(), threshold);
                                installOutboundZlib(ctx.channel(), threshold);
                                return;
                            }
                            case "setup_compression": {
                                pendingThreshold = thresholdOf(msg);
                                return;
                            }
                            case "apply_options": {
                                if (KeelSession.active(ctx.channel())) return;
                                int options = (byte) invoke(msg, "options");
                                Channel ch = ctx.channel();
                                if ((options & 2) != 0 && pendingThreshold >= 0) installInboundZlib(ch, pendingThreshold);
                                ch.writeAndFlush(singleton("net.minecraft.network.protocol.login.ServerboundOptionsAppliedPacket"));
                                if ((options & 2) != 0 && pendingThreshold >= 0) installOutboundZlib(ch, pendingThreshold);
                                return;
                            }
                            case "login_disconnect":
                            case "disconnect": {
                                String reason;
                                try {
                                    reason = String.valueOf(invoke(invoke(msg, "reason"), "getString"));
                                } catch (Exception e) {
                                    reason = String.valueOf(msg);
                                }
                                failure.complete(new IllegalStateException("Disconnected by server: " + reason + " seen=" + seen));
                                return;
                            }
                            case "game_profile":
                            case "login_finished": {
                                Object ack = singleton("net.minecraft.network.protocol.login.ServerboundLoginAcknowledgedPacket");
                                Channel ch = ctx.channel();
                                int options = 0;
                                try { options = (byte) invoke(msg, "options"); } catch (Exception ignored) {}
                                boolean compress = !KeelSession.active(ch) && (options & 2) != 0;
                                if (compress && pendingThreshold >= 0) installInboundZlib(ch, pendingThreshold);
                                ch.writeAndFlush(ack);
                                replaceOutbound(ch, (ChannelHandler) encoderCtor.newInstance(configServerbound));
                                if (compress && pendingThreshold >= 0) installOutboundZlib(ch, pendingThreshold);
                                replaceInbound(ch, (ChannelHandler) decoderCtor.newInstance(configClientbound));
                                ch.config().setAutoRead(true);
                                inConfig = true;
                                return;
                            }
                            case "select_known_packs": {
                                Object reply = Class.forName("net.minecraft.network.protocol.configuration.ServerboundSelectKnownPacks")
                                        .getConstructor(List.class).newInstance(Collections.emptyList());
                                ctx.channel().writeAndFlush(reply);
                                return;
                            }
                            case "finish_configuration": {
                                Object finish = singleton("net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket");
                                Channel ch = ctx.channel();
                                ch.writeAndFlush(finish);
                                // After ServerboundFinishConfigurationPacket (terminal), encoder is unconfigured.
                                // Read PLAY packets as raw ByteBufs after Keel decoders/splitter.
                                ch.pipeline().replace(ch.pipeline().get("inbound_config") != null ? "inbound_config" : "decoder",
                                        "play_raw", new ChannelInboundHandlerAdapter() {
                                            @Override
                                            public void channelRead(ChannelHandlerContext c, Object m) {
                                                if (m instanceof ByteBuf) {
                                                    playBytes.addAndGet(((ByteBuf) m).readableBytes());
                                                    playPackets.incrementAndGet();
                                                    ((ByteBuf) m).release();
                                                } else {
                                                    c.fireChannelRead(m);
                                                }
                                            }
                                        });
                                ch.config().setAutoRead(true);
                                inPlay = true;
                                reachedPlay.complete(null);
                                return;
                            }
                            default:
                                if (inConfig && !inPlay) configPackets.incrementAndGet();
                                break;
                        }
                    } catch (Throwable t) {
                        failure.complete(unwrap(t));
                    }
                }

                @Override
                public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                    failure.complete(cause);
                }

                @Override
                public void channelInactive(ChannelHandlerContext ctx) {
                    failure.complete(new IllegalStateException("Channel closed before PLAY; seen=" + seen));
                }
            };

            ChannelInitializer<Channel> initializer = new ChannelInitializer<Channel>() {
                @Override
                protected void initChannel(Channel ch) throws Exception {
                    ch.pipeline().addLast("splitter", (ChannelHandler) splitterCtor.newInstance(new Object[]{null}));
                    if (mode.equals("tcp")) {
                        TcpLogin.listen(ch, config);
                    }
                    ch.pipeline().addLast("decoder", (ChannelHandler) decoderCtor.newInstance(loginClientbound));
                    ch.pipeline().addLast("prepender", (ChannelHandler) prependerCtor.newInstance());
                    ch.pipeline().addLast("encoder", (ChannelHandler) encoderCtor.newInstance(handshakeServerbound));
                    ch.pipeline().addAfter("prepender", "keel_smoke_write", new ChannelOutboundHandlerAdapter() {
                        @Override
                        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
                            if (Boolean.TRUE.equals(ctx.channel().attr(HELLO_NEXT).get()) && msg instanceof ByteBuf) {
                                if (mode.equals("tcp")) TcpLogin.listen(ctx.channel(), config);
                                ctx.channel().attr(HELLO_NEXT).set(false);
                            }
                            ctx.write(msg, promise);
                        }
                    });
                    ch.pipeline().addLast("keel_smoke_tail", tail);
                }
            };

            Bootstrap bootstrap = new Bootstrap().group(group).channel(NioSocketChannel.class).handler(initializer);
            ChannelFuture connectFuture;
            if (vanilla || mode.equals("tcp")) {
                connectFuture = bootstrap.connect(host, port);
            } else {
                connectFuture = FallbackConnector.connect(bootstrap, InetAddress.getByName(host), port, config);
            }
            connectFuture.syncUninterruptibly();
            Channel channel = connectFuture.channel();

            channel.eventLoop().submit(() -> {
                try {
                    installChannelMetricsIfNeeded(channel);
                    int protocol = protocolVersion();
                    Class<?> intentionType = Class.forName("net.minecraft.network.protocol.handshake.ClientIntentionPacket");
                    Class<?> intentClass = Class.forName("net.minecraft.network.protocol.handshake.ClientIntent");
                    Object loginIntent = Enum.valueOf(intentClass.asSubclass(Enum.class), "LOGIN");
                    Object intention = intentionType.getConstructor(int.class, String.class, int.class, intentClass)
                            .newInstance(protocol, host, port, loginIntent);
                    Class<?> helloType = Class.forName("net.minecraft.network.protocol.login.ServerboundHelloPacket");
                    Object hello = helloType.getConstructor(String.class, UUID.class).newInstance(name, UUID.randomUUID());
                    channel.writeAndFlush(intention).addListener(f -> {
                        if (!f.isSuccess()) failure.complete(f.cause());
                    });
                    replaceOutbound(channel, (ChannelHandler) encoderCtor.newInstance(loginServerbound));
                    channel.attr(HELLO_NEXT).set(true);
                    channel.writeAndFlush(hello).addListener(f -> {
                        if (!f.isSuccess()) failure.complete(f.cause());
                    });
                } catch (Throwable e) {
                    failure.complete(unwrap(e));
                }
                return null;
            });

            Object outcome;
            try {
                outcome = CompletableFuture.anyOf(reachedPlay, failure).get(timeoutSeconds, TimeUnit.SECONDS);
            } catch (java.util.concurrent.TimeoutException timeout) {
                outcome = null;
            } catch (java.util.concurrent.ExecutionException e) {
                outcome = e.getCause();
            }
            if (!reachedPlay.isDone() || outcome instanceof Throwable) {
                Throwable cause = outcome instanceof Throwable ? (Throwable) outcome : new IllegalStateException("Timeout");
                throw new IllegalStateException("Did not reach PLAY cleanly: " + cause + " seen=" + seen, cause);
            }

            Thread.sleep(playSeconds * 1000L);
            if (!channel.isOpen()) throw new IllegalStateException("Channel closed during PLAY");
            if (failure.isDone()) throw new IllegalStateException("Failure during PLAY", failure.get());

            String transport = channel instanceof QuicChannel ? "QUIC" : KeelSession.active(channel) ? "Keel TCP" : "Vanilla TCP";
            ConnectionMetrics metrics = ConnectionMetrics.of(channel);
            long keelChunks = metrics != null && metrics.chunkStats() != null ? metrics.chunkStats().packets() : 0;
            if (!vanilla) {
                if (!KeelSession.active(channel)) throw new IllegalStateException("Expected Keel session on " + mode);
                if (keelChunks < 1) throw new IllegalStateException("Expected Keel-compressed chunks, got " + keelChunks);
            }
            System.out.println("SMOKE_OK mode=" + mode + " transport=" + transport
                    + " keelChunks=" + keelChunks
                    + " configPackets=" + configPackets.get()
                    + " playPackets=" + playPackets.get()
                    + " playBytes=" + playBytes.get());
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    private static void replaceOutbound(Channel channel, ChannelHandler handler) {
        String name = channel.pipeline().get("encoder") != null ? "encoder" : "outbound_config";
        channel.pipeline().replace(name, "encoder", handler);
    }

    private static void replaceInbound(Channel channel, ChannelHandler handler) {
        String name = channel.pipeline().get("decoder") != null ? "decoder" : "inbound_config";
        channel.pipeline().replace(name, "decoder", handler);
        channel.config().setAutoRead(true);
    }

    private static Object singleton(String className) throws Exception {
        try {
            return Class.forName(className).getField("INSTANCE").get(null);
        } catch (NoSuchFieldException e) {
            return Class.forName(className).getConstructor().newInstance();
        }
    }

    private static void installChannelMetricsIfNeeded(Channel channel) {
        if (ConnectionMetrics.of(channel) == null) {
            ConnectionMetrics.install(channel, false, false);
        }
    }

    private static void handleCustomQuery(ChannelHandlerContext ctx, Object packet, boolean inConfig) throws Exception {
        Object idObj = invoke(packet, "transactionId");
        int tx = idObj instanceof Integer ? (Integer) idObj : 0;
        if (!inConfig) {
            ctx.channel().writeAndFlush(simpleAnswer("net.minecraft.network.protocol.login.ServerboundCustomQueryAnswerPacket", tx));
        } else {
            ctx.channel().writeAndFlush(simpleAnswer("net.minecraft.network.protocol.common.ServerboundCustomQueryAnswerPacket", tx));
        }
    }

    private static ChunkCache.Format terrainFormat(String minecraft) {
        String[] pieces = minecraft.split("[.-]");
        int[] parts = new int[3];
        for (int i = 0; i < 3 && i < pieces.length; i++) {
            try { parts[i] = Integer.parseInt(pieces[i]); } catch (NumberFormatException ignored) { parts[i] = 0; }
        }
        if (parts[0] > 26 || (parts[0] == 26 && parts[1] >= 4)) return ChunkCache.Format.BLOCK_BIOMES;
        if (parts[0] == 26) return ChunkCache.Format.COMPACT;
        if (parts[0] == 1 && parts[1] == 21 && parts[2] >= 5) return ChunkCache.Format.FIXED_PALETTES;
        return ChunkCache.Format.NBT;
    }

    private static int thresholdOf(Object msg) throws Exception {
        try {
            return (int) invoke(msg, "getCompressionThreshold");
        } catch (Exception e) {
            return (int) invoke(msg, "compressionThreshold");
        }
    }

    private static void installInboundZlib(Channel channel, int threshold) {
        try {
            if (channel.pipeline().get("decompress") != null) return;
            Object dec = Class.forName("net.minecraft.network.CompressionDecoder")
                    .getConstructor(int.class, boolean.class).newInstance(threshold, false);
            channel.pipeline().addAfter("splitter", "decompress", (ChannelHandler) dec);
        } catch (Exception e) {
            throw new RuntimeException("Cannot install vanilla decompression", e);
        }
    }

    private static void installOutboundZlib(Channel channel, int threshold) {
        try {
            if (channel.pipeline().get("compress") != null) return;
            Object enc = Class.forName("net.minecraft.network.CompressionEncoder")
                    .getConstructor(int.class).newInstance(threshold);
            channel.pipeline().addAfter("prepender", "compress", (ChannelHandler) enc);
        } catch (Exception e) {
            throw new RuntimeException("Cannot install vanilla compression", e);
        }
    }

    private static String packetPath(Object packet) {
        try {
            Object type = invoke(packet, "type");
            Object id = invoke(type, "id");
            Object path = invoke(id, "getPath");
            return String.valueOf(path);
        } catch (Exception e) {
            return packet.getClass().getSimpleName();
        }
    }

    private static Object invoke(Object target, String name) throws Exception {
        return target.getClass().getMethod(name).invoke(target);
    }

    private static Object simpleAnswer(String className, int tx) throws Exception {
        Class<?> type = Class.forName(className);
        for (Constructor<?> ctor : type.getConstructors()) {
            if (ctor.getParameterCount() == 2 && ctor.getParameterTypes()[0] == int.class) {
                return ctor.newInstance(tx, null);
            }
        }
        throw new NoSuchMethodException("2-arg constructor for " + className);
    }

    private static Object staticField(String cls, String name) throws Exception {
        return Class.forName(cls).getField(name).get(null);
    }

    private static int protocolVersion() throws Exception {
        Object v = Class.forName("net.minecraft.SharedConstants").getMethod("getCurrentVersion").invoke(null);
        try {
            return (int) v.getClass().getMethod("protocolVersion").invoke(v);
        } catch (Exception e) {
            Method m = Class.forName("net.minecraft.SharedConstants").getMethod("getProtocolVersion");
            return (int) m.invoke(null);
        }
    }

    private static Throwable unwrap(Throwable t) {
        if (t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null) return t.getCause();
        return t;
    }
}
