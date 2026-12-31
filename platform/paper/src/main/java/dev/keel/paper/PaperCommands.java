package dev.keel.paper;

import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.core.nativeio.QuicStats;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.TrafficFormat;
import dev.keel.netty.chunk.ChunkStats;
import io.netty.channel.Channel;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** {@code /keel status | stats | packets | payloads | diagnose | trace}. */
final class PaperCommands implements CommandExecutor {
    private static final int TOP_PACKETS = 12;
    private final PaperNetwork network;
    private final PaperRuntime runtime;

    PaperCommands(PaperNetwork network, PaperRuntime runtime) {
        this.network = network;
        this.runtime = runtime;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("keel.admin")) {
            sender.sendMessage("You do not have permission to use Keel commands.");
            return true;
        }
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (action) {
            case "status":
                status(sender);
                return true;
            case "stats":
                stats(sender);
                return true;
            case "packets":
                packets(sender, args.length < 2 || !args[1].equalsIgnoreCase("received"));
                return true;
            case "payloads":
                payloads(sender);
                return true;
            case "diagnose":
                status(sender);
                stats(sender);
                return true;
            case "trace":
                trace(sender, args.length < 2 ? "status" : args[1].toLowerCase(Locale.ROOT));
                return true;
            default:
                sender.sendMessage("Usage: /keel status|stats|diagnose|packets [sent|received]|payloads|trace start|stop|status");
                return true;
        }
    }

    private void status(CommandSender sender) {
        int quic = 0, enhanced = 0, vanilla = 0;
        for (Channel channel : network.channels()) {
            ConnectionMetrics metrics = ConnectionMetrics.of(channel);
            if (metrics == null) continue;
            if (metrics.quic() != null) quic++;
            else if (metrics.optimized()) enhanced++;
            else vanilla++;
        }
        sender.sendMessage("Keel " + NativeLibrary.classifier() + " | native: "
                + (NativeLibrary.isAvailable() ? "loaded" : "unavailable")
                + " | QUIC UDP: " + (runtime.config().quicEnabled() ? network.udpPorts() : "disabled")
                + " | Keel TCP: " + (NativeLibrary.isAvailable() && runtime.config().tcpEnabled() ? "enabled" : "disabled"));
        sender.sendMessage("Remote connections: QUIC " + quic + " | Keel TCP " + enhanced + " | Vanilla TCP " + vanilla);
    }

    private void stats(CommandSender sender) {
        Map<ConnectionMetrics, String> live = connections();
        sender.sendMessage("Keel: " + live.size() + " remote connection(s)");
        long now = System.currentTimeMillis();
        live.forEach((metrics, name) -> {
            long seconds = Math.max(1, (now - metrics.openedMillis()) / 1000);
            StringBuilder line = new StringBuilder()
                    .append(name).append(" [").append(metrics.transport()).append("] ")
                    .append(TrafficFormat.duration(now - metrics.openedMillis()))
                    .append(" rx ").append(TrafficFormat.bytes(metrics.streamBytesReceived()))
                    .append(" (").append(TrafficFormat.rate((double) metrics.streamBytesReceived() / seconds)).append(")")
                    .append(" tx ").append(TrafficFormat.bytes(metrics.streamBytesSent()))
                    .append(" (").append(TrafficFormat.rate((double) metrics.streamBytesSent() / seconds)).append(")");
            QuicStats quic = metrics.quicStats();
            if (quic != null) {
                line.append(" | ").append(TrafficFormat.quic(quic))
                        .append(" udp tx ").append(TrafficFormat.bytes(quic.udpBytesSent()));
            }
            ChunkStats chunks = metrics.chunkStats();
            if (chunks != null && chunks.packets() > 0) {
                line.append(" | ").append(TrafficFormat.chunks(chunks));
            }
            if (metrics.tracing()) line.append(" | REC");
            sender.sendMessage(line.toString());
        });
    }

    private void packets(CommandSender sender, boolean sent) {
        Map<String, long[]> totals = ConnectionMetrics.aggregateWithClosed(connections().keySet(), true);
        int countIndex = sent ? 0 : 2;
        int bytesIndex = countIndex + 1;
        long allBytes = 0;
        List<Map.Entry<String, long[]>> entries = new ArrayList<>();
        for (Map.Entry<String, long[]> entry : totals.entrySet()) {
            if (entry.getValue()[countIndex] > 0) {
                entries.add(entry);
                allBytes += entry.getValue()[bytesIndex];
            }
        }
        entries.sort((a, b) -> Long.compare(b.getValue()[bytesIndex], a.getValue()[bytesIndex]));
        sender.sendMessage("Keel: uncompressed packets " + (sent ? "sent" : "received") + ", "
                + TrafficFormat.bytes(allBytes) + " since startup");
        for (Map.Entry<String, long[]> entry : entries.subList(0, Math.min(TOP_PACKETS, entries.size()))) {
            long[] value = entry.getValue();
            sender.sendMessage(String.format(Locale.ROOT, "%6s  %9s  %8d pkts  %s",
                    TrafficFormat.percent(value[bytesIndex], allBytes),
                    TrafficFormat.bytes(value[bytesIndex]), value[countIndex], entry.getKey()));
        }
    }

    private void payloads(CommandSender sender) {
        Map<String, long[]> totals = new LinkedHashMap<>();
        connections().forEach((metrics, name) -> {
            for (var payload : metrics.payloads()) {
                long[] counts = totals.computeIfAbsent(payload.type(), key -> new long[3]);
                counts[0] += payload.sentBytes();
                counts[1] += payload.receivedBytes();
                counts[2] += payload.sentPackets() + payload.receivedPackets();
            }
            var cache = metrics.payloadCache();
            if (cache != null) sender.sendMessage(name + " | " + cache.hits() + " payload references, "
                    + TrafficFormat.bytes(cache.saved()) + " saved before zstd, offer " + TrafficFormat.bytes(cache.uploaded()));
        });
        sender.sendMessage("Keel: live custom payloads, uncompressed bytes by channel (tx / rx)");
        totals.entrySet().stream().sorted((a, b) -> Long.compare(b.getValue()[0] + b.getValue()[1],
                a.getValue()[0] + a.getValue()[1])).limit(TOP_PACKETS).forEach(entry -> {
            long[] counts = entry.getValue();
            sender.sendMessage(entry.getKey() + "  " + TrafficFormat.bytes(counts[0]) + " / "
                    + TrafficFormat.bytes(counts[1]) + "  " + counts[2] + " packets");
        });
    }

    private void trace(CommandSender sender, String action) {
        switch (action) {
            case "start": {
                ConnectionMetrics.TraceSettings settings = runtime.traceSettings();
                ConnectionMetrics.setAutoTrace(settings);
                Map<ConnectionMetrics, String> live = connections();
                live.keySet().forEach(metrics -> metrics.startTrace(settings));
                sender.sendMessage("Keel: recording " + live.size() + " connection(s) and all new ones to "
                        + settings.directory().toAbsolutePath());
                break;
            }
            case "stop":
                ConnectionMetrics.setAutoTrace(null);
                connections().keySet().forEach(ConnectionMetrics::stopTrace);
                sender.sendMessage("Keel: trace recording stopped");
                break;
            case "status": {
                long recording = connections().keySet().stream().filter(ConnectionMetrics::tracing).count();
                sender.sendMessage("Keel: " + recording + " connection(s) recording, new connections "
                        + (ConnectionMetrics.autoTrace() == null ? "not recorded" : "recorded"));
                break;
            }
            default:
                sender.sendMessage("Usage: /keel trace start|stop|status");
        }
    }

    private Map<ConnectionMetrics, String> connections() {
        Map<ConnectionMetrics, String> result = new LinkedHashMap<>();
        for (Channel channel : network.channels()) {
            ConnectionMetrics metrics = ConnectionMetrics.of(channel);
            if (metrics != null && metrics.isOpen()) {
                String name = network.username(channel);
                result.put(metrics, name != null ? name : String.valueOf(channel.remoteAddress()));
            }
        }
        return result;
    }
}
