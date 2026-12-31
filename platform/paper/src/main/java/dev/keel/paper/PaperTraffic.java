package dev.keel.paper;

import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.ServerTraffic;
import dev.keel.netty.TrafficFeed;
import io.netty.channel.Channel;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

/** Samples server totals on the global region scheduler and publishes operator snapshots. */
final class PaperTraffic {
    private final JavaPlugin plugin;
    private final PaperNetwork network;
    private final ServerTraffic traffic = new ServerTraffic();
    private ScheduledTask task;

    PaperTraffic(JavaPlugin plugin, PaperNetwork network) {
        this.plugin = plugin;
        this.network = network;
    }

    void start() {
        task = Bukkit.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, scheduled -> sample(), 20L, 20L);
    }

    void stop() {
        if (task != null) {
            task.cancel();
            task = null;
        }
    }

    private void sample() {
        for (ConnectionMetrics closed : network.closedMetrics()) {
            traffic.joined(closed);
        }
        for (Channel channel : network.channels()) {
            ConnectionMetrics metrics = ConnectionMetrics.of(channel);
            if (metrics != null) traffic.joined(metrics);
        }
        ServerTraffic.Snapshot snapshot = traffic.sample(System.currentTimeMillis());
        for (Channel channel : network.channels()) {
            String username = network.username(channel);
            if (username == null) continue;
            Player player;
            try {
                player = Bukkit.getPlayerExact(username);
            } catch (RuntimeException unavailable) {
                player = null;
            }
            if (player == null) {
                publish(channel, false, snapshot);
                continue;
            }
            final Player online = player;
            try {
                online.getScheduler().run(plugin, scheduled -> publish(channel, online.isOp(), snapshot),
                        () -> publish(channel, false, snapshot));
            } catch (RuntimeException error) {
                publish(channel, false, snapshot);
            }
        }
    }

    private void publish(Channel channel, boolean operator, ServerTraffic.Snapshot snapshot) {
        if (!channel.isActive()) return;
        try {
            channel.eventLoop().execute(() -> {
                if (channel.isActive()) TrafficFeed.publish(channel, operator, snapshot);
            });
        } catch (RuntimeException ignored) {
            // The channel's event loop is shutting down.
        }
    }
}
