package dev.keel.netty;

import dev.keel.core.log.KeelLog;
import dev.keel.core.nativeio.NativeException;
import dev.keel.core.nativeio.NativeSession;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.play.PlayCompression;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.CoalescingBufferQueue;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.flush.FlushConsolidationHandler;

import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;

/** Keel frames contain the ordinary length-prefixed stream, inside the vanilla ciphers. */
public final class TcpStream extends SimpleChannelInboundHandler<ByteBuf> {
    private final NativeSession session;
    private boolean ready;

    private TcpStream(NativeSession session) {
        this.session = session;
    }

    /** Whether this channel already switched from Minecraft framing to Keel frames. */
    public static boolean installed(Channel channel) {
        return channel.pipeline().get("keel_decode") != null;
    }

    static void install(Channel channel, NativeSession session, boolean server) throws NativeException {
        TcpStream stream = new TcpStream(session);
        channel.pipeline().addBefore("splitter", "keel_decode", stream);
        channel.pipeline().addBefore("prepender", "keel_encode", new Encoder(channel, session));
        channel.pipeline().addAfter("keel_encode", "keel_flush", new FlushConsolidationHandler(32, true));
        if (server) stream.activate(channel, true);
    }

    private void activate(Channel channel, boolean server) throws NativeException {
        KeelSession.activate(channel, session.capabilities());
        ChunkCache.install(channel, server, "splitter");
        PlayCompression.install(channel, server, "splitter");
        TrafficFeed.install(channel, server);
        ready = true;
        KeelLog.info("Keel TCP " + (server ? "accepted from " : "connected to ") + channel.remoteAddress());
    }

    static int read(NativeSession session, ByteBuf data) throws NativeException {
        ByteBuf direct = contiguous(data);
        try {
            return session.read(direct.nioBuffer(), 0, direct.readableBytes());
        } finally {
            direct.release();
        }
    }

    private static ByteBuf contiguous(ByteBuf data) {
        if (data.isDirect() && data.nioBufferCount() == 1) return data.retain();
        return data.alloc().directBuffer(data.readableBytes()).writeBytes(data, data.readerIndex(), data.readableBytes());
    }

    @Override protected void channelRead0(ChannelHandlerContext ctx, ByteBuf data) throws Exception {
        try {
            long started = System.nanoTime();
            int size = read(session, data);
            ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
            if (metrics != null) metrics.decoded(System.nanoTime() - started);
            if (!ready && session.peerAccepted()) activate(ctx.channel(), false);
            if (size == 0) return;
            ByteBuf plain = ctx.alloc().directBuffer(size);
            try {
                plain.writerIndex(session.drainApp(plain.nioBuffer(0, size), 0, size));
            } catch (Exception error) {
                plain.release();
                throw error;
            }
            ctx.fireChannelRead(plain);
        } catch (Exception error) {
            ctx.close();
            throw error;
        }
    }

    private static final class Encoder extends ChannelOutboundHandlerAdapter {
        private static final int BATCH = 256 << 10;
        private final NativeSession session;
        private final CoalescingBufferQueue queue;

        Encoder(Channel channel, NativeSession session) {
            this.session = session;
            queue = newQueue(channel);
        }

        private static CoalescingBufferQueue newQueue(Channel channel) {
            try {
                return new CoalescingBufferQueue(channel, 8, true);
            } catch (NoSuchMethodError olderNetty) {
                // Minecraft 1.12 ships 4.1.9, before pending-byte accounting was added.
                return new CoalescingBufferQueue(channel, 8);
            }
        }

        @Override public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
            if (!(msg instanceof ByteBuf)) {
                drain(ctx);
                ctx.write(msg, promise);
                return;
            }
            queue.add((ByteBuf) msg, promise);
            if (queue.readableBytes() >= BATCH) drain(ctx);
        }

        @Override public void flush(ChannelHandlerContext ctx) throws Exception {
            drain(ctx);
            ctx.flush();
        }

        private void drain(ChannelHandlerContext ctx) throws NativeException {
            while (!queue.isEmpty()) {
                ChannelPromise promise = ctx.newPromise();
                ByteBuf batch = queue.remove(BATCH, promise);
                ByteBuf wire = null;
                try {
                    long started = System.nanoTime();
                    ByteBuf input = contiguous(batch);
                    int size;
                    try {
                        size = session.write(input.nioBuffer(), 0, input.readableBytes());
                    } finally {
                        input.release();
                    }
                    wire = ctx.alloc().directBuffer(size);
                    ByteBuffer buffer = wire.nioBuffer(0, size);
                    wire.writerIndex(session.drainWire(buffer, 0, size));
                    ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
                    if (metrics != null) metrics.encoded(System.nanoTime() - started);
                    ctx.write(wire, promise).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                    wire = null;
                } catch (NativeException | RuntimeException error) {
                    promise.tryFailure(error);
                    ctx.close();
                    throw error;
                } finally {
                    batch.release();
                    if (wire != null) wire.release();
                }
            }
        }

        @Override public void handlerRemoved(ChannelHandlerContext ctx) {
            queue.releaseAndFailAll(new ClosedChannelException());
        }
    }
}
