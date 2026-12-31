package dev.keel.paper;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

/** Runs after Minecraft's Connection so channel state is initialized. */
final class PaperLifecycleHandler extends ChannelInboundHandlerAdapter {
    static final String NAME = "keel_lifecycle";
    private final PaperNetwork network;

    PaperLifecycleHandler(PaperNetwork network) {
        this.network = network;
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception {
        network.onChannelActive(ctx.channel());
        super.channelActive(ctx);
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        network.onChannelClose(ctx.channel());
        super.channelInactive(ctx);
    }
}
