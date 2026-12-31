package dev.keel.paper;

import dev.keel.core.config.KeelConfig;
import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.QuicServer;
import dev.keel.core.server.QuicListeners;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.KeelSession;
import dev.keel.netty.QuicChannel;
import dev.keel.netty.TcpLogin;
import dev.keel.netty.TcpStream;
import dev.keel.netty.TrafficFeed;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.chunk.TerrainHistory;
import dev.keel.netty.play.PlayCompression;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.AttributeKey;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Paper/Folia server integration: channel injection, QUIC listener and TCP login upgrade. */
final class PaperNetwork {
    private static final AttributeKey<String> USERNAME = AttributeKey.valueOf("keel:paper_username");
    private static final AttributeKey<Boolean> READY = AttributeKey.valueOf("keel:paper_ready");
    private static final long QUERY_TIMEOUT_MILLIS = Long.getLong("keel.paperQueryMillis", 2000L);

    private final JavaPlugin plugin;
    private final PaperRuntime runtime;
    private final KeelConfig config;
    private final Object minecraftServer;
    private final Object connectionListener;
    private final Class<?> connectionClass;
    private final Class<?> packetFlowClass;
    private final Object serverbound;
    private final Field connectionChannelField;
    private final Field connectionListenerField;
    private final Field pendingField;
    private final Field pendingFlagField;
    private final Method connectionsMethod;
    private final Method configureSerialization;
    private final Constructor<?> connectionConstructor;
    private final Constructor<?> handshakeConstructor;
    private final Method configurePacketHandler;
    private final Method setHandshakeListener;
    private final Map<Channel, Object> connections = new ConcurrentHashMap<>();
    private final Map<Channel, QuicChannel> quicChannels = new ConcurrentHashMap<>();
    private final Set<Channel> channels = ConcurrentHashMap.newKeySet();
    private final Set<Channel> proxied = ConcurrentHashMap.newKeySet();
    private final Map<String, List<LoginCandidate>> candidates = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<ConnectionMetrics> closedMetrics = new ConcurrentLinkedQueue<>();
    private final List<QuicServer> quicServers = new CopyOnWriteArrayList<>();
    private final AtomicBoolean started = new AtomicBoolean();
    private NioEventLoopGroup quicGroup;
    private Class<?> holderClass;
    private Class<?> keyClass;
    private Method removeListenerMethod;
    private Method callListenersMethod;
    private Object listenerKey;

    PaperNetwork(JavaPlugin plugin, PaperRuntime runtime) {
        this.plugin = plugin;
        this.runtime = runtime;
        this.config = runtime.config();
        try {
            Object craftServer = Bukkit.getServer();
            Method getServer = craftServer.getClass().getMethod("getServer");
            this.minecraftServer = getServer.invoke(craftServer);
            Method getConnection = findMethod(minecraftServer.getClass(), "getConnection", 0);
            this.connectionListener = getConnection.invoke(minecraftServer);
            this.connectionClass = Class.forName("net.minecraft.network.Connection");
            this.packetFlowClass = Class.forName("net.minecraft.network.protocol.PacketFlow");
            this.serverbound = packetFlow(packetFlowClass);
            this.connectionChannelField = field(connectionClass, "channel");
            this.connectionListenerField = field(connectionClass, "packetListener");
            Class<?> listenerClass = connectionListener.getClass();
            this.pendingField = field(listenerClass, "pending", "pendingConnections");
            this.pendingFlagField = field(connectionClass, "isPending");
            this.connectionsMethod = findMethod(listenerClass, "getConnections", 0);
            this.configureSerialization = findMethod(connectionClass, "configureSerialization", 4);
            this.connectionConstructor = connectionClass.getConstructor(packetFlowClass);
            Class<?> mcClass = Class.forName("net.minecraft.server.MinecraftServer");
            Class<?> handshakeClass = Class.forName("net.minecraft.server.network.ServerHandshakePacketListenerImpl");
            this.handshakeConstructor = handshakeClass.getConstructor(mcClass, connectionClass);
            this.configurePacketHandler = findMethod(connectionClass, "configurePacketHandler", 1);
            this.setHandshakeListener = findMethod(connectionClass, "setListenerForServerboundHandshake", 1);
        } catch (ReflectiveOperationException | RuntimeException error) {
            throw new IllegalStateException("Unsupported Paper server internals", error);
        }
    }

    void start() {
        if (!started.compareAndSet(false, true)) return;
        registerChannelListener();
        installExistingChannels();
        startQuic();
    }

    Listener loginListener() {
        return new Listener() {
            @EventHandler(priority = EventPriority.LOW)
            public void onPreLogin(AsyncPlayerPreLoginEvent event) {
                handlePreLogin(event);
            }
        };
    }

    void stop() {
        if (!started.compareAndSet(true, false)) return;
        for (QuicServer server : quicServers) {
            try {
                server.close();
            } catch (RuntimeException error) {
                KeelLog.debug("Could not close QUIC endpoint: " + error);
            }
        }
        quicServers.clear();
        for (QuicChannel quic : new ArrayList<>(quicChannels.values())) {
            try {
                quic.close();
            } catch (RuntimeException ignored) {
                // Channel is already closing.
            }
        }
        if (quicGroup != null) {
            quicGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
            quicGroup = null;
        }
        if (holderClass != null && removeListenerMethod != null && listenerKey != null) {
            try {
                removeListenerMethod.invoke(null, listenerKey);
            } catch (ReflectiveOperationException error) {
                KeelLog.debug("Could not remove Paper channel listener: " + error);
            }
        }
        for (Channel channel : new ArrayList<>(channels)) {
            try {
                channel.eventLoop().execute(() -> cleanupChannel(channel));
            } catch (RuntimeException ignored) {
                // Event loop is already shutting down.
            }
        }
        channels.clear();
        connections.clear();
        quicChannels.clear();
        proxied.clear();
        candidates.clear();
    }

    Set<Channel> channels() {
        return Collections.unmodifiableSet(channels);
    }

    String username(Channel channel) {
        return channel.attr(USERNAME).get();
    }

    List<ConnectionMetrics> closedMetrics() {
        List<ConnectionMetrics> result = new ArrayList<>();
        ConnectionMetrics metric;
        while ((metric = closedMetrics.poll()) != null) result.add(metric);
        return result;
    }

    String udpPorts() {
        List<Integer> ports = new ArrayList<>();
        for (QuicServer server : quicServers) ports.add(server.port());
        return ports.toString();
    }

    private void registerChannelListener() {
        try {
            holderClass = Class.forName("io.papermc.paper.network.ChannelInitializeListenerHolder");
            Class<?> listenerType = Class.forName("io.papermc.paper.network.ChannelInitializeListener");
            keyClass = Class.forName("net.kyori.adventure.key.Key");
            Object key = keyClass.getMethod("key", String.class, String.class).invoke(null, "keel", "paper");
            Object listener = Proxy.newProxyInstance(listenerType.getClassLoader(), new Class<?>[]{listenerType},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "afterInitChannel":
                                Channel channel = (Channel) args[0];
                                if (channel.eventLoop().inEventLoop()) installChannel(channel);
                                else channel.eventLoop().execute(() -> installChannel(channel));
                                return null;
                            case "toString": return "KeelPaperChannelListener";
                            case "hashCode": return System.identityHashCode(proxy);
                            case "equals": return proxy == args[0];
                            default: throw new UnsupportedOperationException(method.toString());
                        }
                    });
            holderClass.getMethod("addListener", keyClass, listenerType).invoke(null, key, listener);
            removeListenerMethod = holderClass.getMethod("removeListener", keyClass);
            callListenersMethod = holderClass.getMethod("callListeners", Channel.class);
            listenerKey = key;
            KeelLog.debug("Registered Paper channel initialization listener");
        } catch (ReflectiveOperationException | RuntimeException error) {
            KeelLog.warn("Paper channel listener is unavailable; only the QUIC endpoint will use Keel: " + error);
        }
    }

    @SuppressWarnings("unchecked")
    private void installExistingChannels() {
        try {
            Object value = connectionsMethod.invoke(connectionListener);
            if (!(value instanceof List<?>)) return;
            for (Object connection : new ArrayList<>((List<Object>) value)) {
                Object channel = connectionChannelField.get(connection);
                if (channel instanceof Channel) {
                    Channel real = (Channel) channel;
                    if (real.eventLoop().inEventLoop()) installChannel(real);
                    else real.eventLoop().execute(() -> installChannel(real));
                }
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            KeelLog.debug("Could not inspect existing connections: " + error);
        }
    }

    private void installChannel(Channel channel) {
        try {
            ChannelPipeline pipeline = channel.pipeline();
            if (pipeline.get(PaperPacketHandler.NAME) != null) return;
            ChannelHandler packetHandler = pipeline.get("packet_handler");
            if (packetHandler == null || !connectionClass.isInstance(packetHandler)) return;
            if (pipeline.get("splitter") == null || pipeline.get("prepender") == null) {
                KeelLog.debug("Skipping channel without packet framing handlers: " + channel);
                return;
            }
            connections.put(channel, packetHandler);
            channels.add(channel);
            ConnectionMetrics.install(channel, true, true);
            if (config.chunkDeltas()) {
                Channel parent = channel.parent();
                if (parent != null) {
                    synchronized (parent) {
                        if (TerrainHistory.of(parent) == null) new TerrainHistory().attach(parent);
                    }
                }
            }
            String captureAfter = pipeline.get("decompress") != null ? "decompress" : "splitter";
            pipeline.addAfter(captureAfter, PaperCaptureHandler.NAME, new PaperCaptureHandler(this));
            pipeline.addBefore("packet_handler", PaperPacketHandler.NAME, new PaperPacketHandler(this));
            String encodeAfter = pipeline.get("compress") != null ? "compress" : "prepender";
            pipeline.addAfter(encodeAfter, PaperEncodeHandler.NAME, new PaperEncodeHandler(runtime));
            pipeline.addAfter("packet_handler", PaperLifecycleHandler.NAME, new PaperLifecycleHandler(this));
            channel.closeFuture().addListener(done -> onChannelClose(channel));
            KeelLog.debug("Installed Keel packet hooks on " + channel);
        } catch (RuntimeException error) {
            KeelLog.error("Could not install Keel packet hooks", error);
        }
    }

    @SuppressWarnings("unchecked")
    private void setupQuicChannel(Channel channel) {
        try {
            ChannelPipeline pipeline = channel.pipeline();
            configureSerialization.invoke(null, pipeline, serverbound, false, null);
            Object connection = connectionConstructor.newInstance(serverbound);
            configurePacketHandler.invoke(connection, pipeline);
            Object handshake = handshakeConstructor.newInstance(minecraftServer, connection);
            setHandshakeListener.invoke(connection, handshake);
            if (!registerWithFolia(connection)) {
                if (pendingFlagField != null) pendingFlagField.setBoolean(connection, true);
                if (pendingField != null) {
                    Object pending = pendingField.get(connectionListener);
                    if (pending instanceof Queue<?>) ((Queue<Object>) pending).add(connection);
                }
            }
            connections.put(channel, connection);
            if (callListenersMethod != null) {
                callListenersMethod.invoke(null, channel);
            } else {
                installChannel(channel);
            }
            if (channel.pipeline().get(PaperPacketHandler.NAME) == null) {
                installChannel(channel);
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            KeelLog.error("Could not create a QUIC Minecraft connection", error);
            channel.close();
        }
    }

    private void startQuic() {
        if (!config.quicEnabled() || !NativeLibrary.isAvailable()) return;
        int port = Bukkit.getServer().getPort();
        if (port <= 0) {
            KeelLog.warn("Server port is unknown; QUIC is disabled");
            return;
        }
        InetAddress address = null;
        String ip = Bukkit.getServer().getIp();
        if (ip != null && !ip.isEmpty()) {
            try {
                address = InetAddress.getByName(ip);
            } catch (Exception error) {
                KeelLog.warn("Could not resolve bind address " + ip + "; binding all interfaces");
            }
        }
        int quicPort = config.quicPort() != 0 ? config.quicPort() : port;
        quicGroup = new NioEventLoopGroup(2, runnable -> {
            Thread thread = new Thread(runnable, "Keel QUIC");
            thread.setDaemon(true);
            return thread;
        });
        ChannelInitializer<Channel> initializer = new ChannelInitializer<Channel>() {
            @Override
            protected void initChannel(Channel channel) {
                setupQuicChannel(channel);
            }
        };
        QuicServer server = QuicListeners.open(config, address, port,
                QuicChannel.acceptor(quicGroup, new InetSocketAddress(address, quicPort), initializer, config));
        if (server != null) {
            quicServers.add(server);
            KeelLog.info("Keel Paper plugin listening for QUIC on udp/" + server.port());
        }
    }

    void onChannelActive(Channel channel) {
        if (channel instanceof QuicChannel) {
            ensureKeelActive(channel);
        }
    }

    void afterInbound(Channel channel, String packetName) {
        ensureKeelActive(channel);
    }

    /** Installs the encryption/compression proxy and Keel transforms once the session is accepted. */
    void ensureKeelActive(Channel channel) {
        if (!channel.isOpen() || Boolean.TRUE.equals(channel.attr(READY).get()) || !KeelSession.active(channel)) return;
        if (!channel.eventLoop().inEventLoop()) {
            channel.eventLoop().execute(() -> ensureKeelActive(channel));
            return;
        }
        Object connection = connections.get(channel);
        if (connection == null) {
            ChannelHandler handler = channel.pipeline().get("packet_handler");
            if (handler != null && connectionClass.isInstance(handler)) {
                connection = handler;
                connections.put(channel, connection);
            }
        }
        if (connection == null) return;
        try {
            Object current = connectionChannelField.get(connection);
            if (current == null) {
                // Connection.channelActive forwards before assigning its channel field.
                channel.eventLoop().execute(() -> ensureKeelActive(channel));
                return;
            }
            if (current == channel) {
                QuicChannel quic = channel instanceof QuicChannel q ? q : null;
                if (quic != null) quicChannels.put(channel, quic);
                Channel proxy = PaperPipelineProxy.wrap(channel, quic);
                connectionChannelField.set(connection, proxy);
                proxied.add(channel);
            }
        } catch (ReflectiveOperationException error) {
            KeelLog.error("Could not install Keel login pipeline proxy", error);
            return;
        }
        ChunkCache.install(channel, true, "splitter");
        PlayCompression.install(channel, true, "splitter");
        if (channel.pipeline().get("keel_traffic") == null) TrafficFeed.install(channel, true);
        clearCompressionThreshold(connection);
        channel.attr(READY).set(true);
        KeelLog.debug("Keel transport active on " + channel);
    }

    private void clearCompressionThreshold(Object connection) {
        try {
            Object login = connectionListenerField.get(connection);
            if (login == null) return;
            Field threshold = field(login.getClass(), "requestedCompressionThreshold");
            if (threshold != null && threshold.getType() == OptionalInt.class) {
                threshold.set(login, OptionalInt.empty());
            }
        } catch (ReflectiveOperationException | RuntimeException error) {
            KeelLog.debug("Could not clear compression threshold: " + error);
        }
    }

    void loginStart(Channel channel, String username) {
        if (username == null || username.isEmpty()) return;
        channel.attr(USERNAME).set(username);
        String key = username.toLowerCase(Locale.ROOT);
        List<LoginCandidate> list = candidates.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>());
        list.removeIf(candidate -> !candidate.channel.isActive() || candidate.channel == channel);
        if (list.size() < 8) list.add(new LoginCandidate(channel, channel.remoteAddress()));
    }

    void loginClosed(Channel channel) {
        for (List<LoginCandidate> list : candidates.values()) {
            list.removeIf(candidate -> candidate.channel == channel);
        }
    }

    private void handlePreLogin(AsyncPlayerPreLoginEvent event) {
        if (!config.tcpEnabled() || !NativeLibrary.isAvailable()) return;
        String username = event.getName();
        if (username == null) return;
        Channel channel = takeCandidate(username, event.getAddress());
        if (channel == null || !channel.isActive()) return;
        if (!TcpLogin.enabled(channel, config) || KeelSession.active(channel) || TcpStream.installed(channel)) return;
        if (channel.pipeline().get("compress") != null || channel.pipeline().get("decompress") != null) return;
        CompletableFuture<Void> waiting = TcpLogin.query(channel, config);
        try {
            waiting.get(QUERY_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            TcpLogin.abort(channel, waiting);
            KeelLog.debug("Timed out waiting for the Keel TCP hello from " + username);
            return;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            TcpLogin.abort(channel, waiting);
            return;
        } catch (ExecutionException failure) {
            KeelLog.debug("Keel TCP query failed for " + username + ": " + failure.getCause());
            return;
        }
        if (!KeelSession.active(channel)) return;
        try {
            channel.eventLoop().submit(() -> ensureKeelActive(channel)).get(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException error) {
            KeelLog.debug("Could not finish Keel setup for " + username + ": " + error);
        }
    }

    private Channel takeCandidate(String username, InetAddress address) {
        List<LoginCandidate> list = candidates.get(username.toLowerCase(Locale.ROOT));
        if (list == null) return null;
        LoginCandidate best = null;
        for (LoginCandidate candidate : list) {
            if (!candidate.channel.isActive()) continue;
            if (address != null && matches(candidate.remote, address)) {
                best = candidate;
                break;
            }
            if (best == null) best = candidate;
        }
        if (best == null) return null;
        list.remove(best);
        return best.channel;
    }

    private static boolean matches(SocketAddress remote, InetAddress address) {
        if (!(remote instanceof InetSocketAddress)) return false;
        InetAddress candidate = ((InetSocketAddress) remote).getAddress();
        return candidate != null && candidate.equals(address);
    }

    void onChannelClose(Channel channel) {
        channels.remove(channel);
        connections.remove(channel);
        quicChannels.remove(channel);
        proxied.remove(channel);
        loginClosed(channel);
        ConnectionMetrics metrics = ConnectionMetrics.of(channel);
        if (metrics != null) closedMetrics.add(metrics);
    }

    private void cleanupChannel(Channel channel) {
        try {
            Object connection = connections.get(channel);
            if (connection != null && proxied.remove(channel) && connectionChannelField.get(connection) != channel) {
                connectionChannelField.set(connection, channel);
            }
            ChannelPipeline pipeline = channel.pipeline();
            for (String name : new String[]{PaperPacketHandler.NAME, PaperEncodeHandler.NAME,
                    PaperCaptureHandler.NAME, PaperLifecycleHandler.NAME, ConnectionMetrics.HANDLER_NAME}) {
                if (pipeline.get(name) != null) pipeline.remove(name);
            }
        } catch (RuntimeException | ReflectiveOperationException ignored) {
            // The channel is closing or already closed.
        }
    }

    private static Method findMethod(Class<?> type, String name, int parameters) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            for (Method method : current.getDeclaredMethods()) {
                if (method.getName().equals(name) && method.getParameterCount() == parameters) {
                    method.setAccessible(true);
                    return method;
                }
            }
        }
        throw new IllegalStateException("Missing method " + name + "/" + parameters + " on " + type.getName());
    }

    private boolean registerWithFolia(Object connection) {
        try {
            Class<?> regionizedServer = Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            Method getInstance = regionizedServer.getMethod("getInstance");
            Method addConnection = regionizedServer.getMethod("addConnection", connectionClass);
            Object instance = getInstance.invoke(null);
            if (instance != null) {
                addConnection.invoke(instance, connection);
                return true;
            }
            return false;
        } catch (ClassNotFoundException notFolia) {
            return false;
        } catch (ReflectiveOperationException | RuntimeException error) {
            KeelLog.warn("Could not register QUIC connection with Folia RegionizedServer: " + error);
            return false;
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object packetFlow(Class<?> type) {
        return Enum.valueOf((Class) type, "SERVERBOUND");
    }

    private static Field field(Class<?> type, String... names) {
        for (String name : names) {
            for (Class<?> current = type; current != null; current = current.getSuperclass()) {
                try {
                    Field field = current.getDeclaredField(name);
                    field.setAccessible(true);
                    return field;
                } catch (NoSuchFieldException ignored) {
                    // Search the next superclass.
                }
            }
        }
        return null;
    }

    private static final class LoginCandidate {
        final Channel channel;
        final SocketAddress remote;

        LoginCandidate(Channel channel, SocketAddress remote) {
            this.channel = channel;
            this.remote = remote;
        }
    }
}
