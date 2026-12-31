package dev.keel.paper;

import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.KeelSession;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;

/** Packet-boundary hooks in front of Minecraft's Connection handler. */
final class PaperPacketHandler extends ChannelDuplexHandler {
    static final String NAME = "keel_packet";
    private static final ThreadLocal<PacketInfo> CURRENT = new ThreadLocal<>();
    private final PaperNetwork network;

    PaperPacketHandler(PaperNetwork network) {
        this.network = network;
    }

    static PacketInfo current() {
        return CURRENT.get();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        if (!PaperPackets.isPacket(msg)) {
            ctx.fireChannelRead(msg);
            return;
        }
        String name = PaperPackets.name(msg);
        ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
        if (metrics != null) {
            ByteBuf raw = PaperCaptureHandler.raw();
            metrics.packetReceived(name, raw, 0, raw == null ? 0 : raw.readableBytes());
        }
        ctx.fireChannelRead(msg);
        network.afterInbound(ctx.channel(), name);
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (!PaperPackets.isPacket(msg)) {
            ctx.write(msg, promise);
            return;
        }
        network.ensureKeelActive(ctx.channel());
        if (KeelSession.active(ctx.channel()) && PaperPackets.isCompressionPacket(msg)) {
            // Keel replaces vanilla zlib with its own stream codec.
            promise.trySuccess();
            return;
        }
        String name = PaperPackets.name(msg);
        boolean chunk = PaperPackets.isChunk(msg);
        int[] light = chunk ? PaperPackets.lightCounts(msg) : null;
        PacketInfo previous = CURRENT.get();
        CURRENT.set(new PacketInfo(name, chunk, light));
        try {
            ctx.write(msg, promise);
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    static final class PacketInfo {
        final String name;
        final boolean chunk;
        final int[] light;

        PacketInfo(String name, boolean chunk, int[] light) {
            this.name = name;
            this.chunk = chunk;
            this.light = light == null ? new int[]{0, 0} : light;
        }
    }
}
