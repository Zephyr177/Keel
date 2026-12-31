package dev.keel.paper;

import dev.keel.netty.ConnectionMetrics;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;

import java.nio.charset.StandardCharsets;

/**
 * Sits after the frame splitter. Captures packet bytes for metrics and records the
 * username from the login hello before Minecraft decodes the packet.
 */
final class PaperCaptureHandler extends ChannelInboundHandlerAdapter {
    static final String NAME = "keel_capture";
    private static final ThreadLocal<ByteBuf> RAW = new ThreadLocal<>();
    private final PaperNetwork network;
    private int state;

    PaperCaptureHandler(PaperNetwork network) {
        this.network = network;
    }

    static ByteBuf raw() {
        return RAW.get();
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
        ByteBuf raw = null;
        if (msg instanceof ByteBuf) {
            ByteBuf in = (ByteBuf) msg;
            inspect(ctx, in);
            if (ConnectionMetrics.of(ctx.channel()) != null) {
                raw = in.retainedDuplicate();
                RAW.set(raw);
            }
        }
        try {
            ctx.fireChannelRead(msg);
        } finally {
            if (raw != null) {
                RAW.remove();
                raw.release();
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        network.loginClosed(ctx.channel());
        super.channelInactive(ctx);
    }

    private void inspect(ChannelHandlerContext ctx, ByteBuf in) {
        if (state >= 2) return;
        int start = in.readerIndex();
        int end = in.writerIndex();
        int[] id = readVarInt(in, start, end);
        if (id == null) return;
        int index = id[1];
        if (state == 0) {
            if (id[0] != 0) {
                state = 2;
                return;
            }
            int[] protocol = readVarInt(in, index, end);
            if (protocol == null) return;
            index = protocol[1];
            int[] host = readString(in, index, end);
            if (host == null) return;
            index = host[1];
            if (index + 2 > end) return;
            index += 2;
            int[] next = readVarInt(in, index, end);
            if (next == null) return;
            state = next[0] == 2 ? 1 : 2;
            return;
        }
        if (id[0] != 0) {
            state = 2;
            return;
        }
        int[] name = readString(in, index, end);
        if (name == null) return;
        state = 3;
        network.loginStart(ctx.channel(), in.toString(name[2], name[0], StandardCharsets.UTF_8));
    }

    private static int[] readVarInt(ByteBuf in, int index, int end) {
        int value = 0;
        for (int i = 0; i < 5; i++) {
            if (index >= end) return null;
            int b = in.getUnsignedByte(index++);
            value |= (b & 0x7f) << (7 * i);
            if ((b & 0x80) == 0) return new int[]{value, index};
        }
        return null;
    }

    /** Returns {@code [length, nextIndex, startIndex]} for a Minecraft String. */
    private static int[] readString(ByteBuf in, int index, int end) {
        int[] length = readVarInt(in, index, end);
        if (length == null || length[0] < 0 || length[0] > 4096) return null;
        int start = length[1];
        int next = start + length[0];
        if (next > end) return null;
        return new int[]{length[0], next, start};
    }
}
