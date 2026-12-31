package dev.keel.paper;

import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.chunk.ChunkCache;
import dev.keel.netty.play.PayloadCache;
import dev.keel.netty.play.PlayCompression;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;

/** Applies Keel packet transforms after Minecraft serialized a packet and before framing. */
final class PaperEncodeHandler extends ChannelOutboundHandlerAdapter {
    static final String NAME = "keel_paper_encode";
    private final PaperRuntime runtime;

    PaperEncodeHandler(PaperRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) throws Exception {
        if (!(msg instanceof ByteBuf)) {
            ctx.write(msg, promise);
            return;
        }
        PaperPacketHandler.PacketInfo info = PaperPacketHandler.current();
        if (info != null) {
            ByteBuf packet = (ByteBuf) msg;
            ConnectionMetrics metrics = ConnectionMetrics.of(ctx.channel());
            if (metrics != null) {
                metrics.packetSent(info.name, packet, packet.readerIndex(), packet.readableBytes());
                if (metrics.optimized()) {
                    if ("custom_payload".equals(info.name)) {
                        PayloadCache cache = PayloadCache.of(ctx.channel());
                        if (cache != null && cache.encode(packet, runtime.config().publicChannels())) {
                            ctx.write(packet, promise);
                            return;
                        }
                    }
                    if (info.chunk) {
                        ChunkCache.encode(ctx.channel(), packet, info.light[0], info.light[1], runtime.chunkFormat());
                    }
                    PlayCompression.encode(ctx.channel(), info.name, packet);
                }
            }
        }
        ctx.write(msg, promise);
    }
}
