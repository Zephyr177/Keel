package dev.keel.paper;

import dev.keel.core.Keel;
import dev.keel.core.config.KeelConfig;
import dev.keel.core.log.KeelLog;
import dev.keel.core.log.LogLevel;
import dev.keel.core.nativeio.NativeLibrary;
import dev.keel.netty.ConnectionMetrics;
import dev.keel.netty.chunk.ChunkCache;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import java.util.logging.Level;

/** Loader-independent runtime state for the Paper/Folia plugin. */
final class PaperRuntime {
    private final JavaPlugin plugin;
    private final Path dataDir;
    private final Path traceDir;
    private volatile KeelConfig config = KeelConfig.DEFAULTS;
    private final String minecraft;
    private final String apiVersion;
    private final ChunkCache.Format terrain;

    PaperRuntime(JavaPlugin plugin) {
        this.plugin = plugin;
        this.dataDir = plugin.getDataFolder().toPath();
        this.traceDir = dataDir.resolve("traces");
        Properties metadata = metadata();
        this.minecraft = metadata.getProperty("minecraft", fallbackMinecraft());
        this.apiVersion = metadata.getProperty("apiVersion", "1.20");
        this.terrain = PaperLayout.parseTerrain(metadata.getProperty("terrain"), this.minecraft);
    }

    void initialize() {
        Level julLevel = plugin.getLogger().isLoggable(Level.FINE) ? Level.FINE : Level.INFO;
        KeelLog.install((level, logger, message, error) -> {
            String line = logger.equals("keel") ? message : "[" + logger + "] " + message;
            switch (level) {
                case ERROR: plugin.getLogger().log(Level.SEVERE, line, error); break;
                case WARN: plugin.getLogger().log(Level.WARNING, line, error); break;
                case INFO: plugin.getLogger().log(Level.INFO, line, error); break;
                case DEBUG: plugin.getLogger().log(Level.FINE, line, error); break;
                default: plugin.getLogger().log(Level.FINEST, line, error); break;
            }
        }, julLevel == Level.FINE ? LogLevel.DEBUG : LogLevel.INFO);
        try {
            Files.createDirectories(dataDir);
            config = KeelConfig.load(dataDir.resolve(Keel.MOD_ID + ".properties"));
        } catch (IOException e) {
            KeelLog.error("Could not read configuration, using defaults", e);
        }
        NativeLibrary.load(dataDir.resolve("natives"));
        if (config.traceEnabled()) {
            ConnectionMetrics.setAutoTrace(traceSettings());
        }
    }

    void close() {
        ConnectionMetrics.setAutoTrace(null);
    }

    KeelConfig config() {
        return config;
    }

    Path dataDir() {
        return dataDir;
    }

    String minecraft() {
        return minecraft;
    }

    String apiVersion() {
        return apiVersion;
    }

    ChunkCache.Format chunkFormat() {
        return terrain;
    }

    ConnectionMetrics.TraceSettings traceSettings() {
        return new ConnectionMetrics.TraceSettings(traceDir, (long) config.traceMaxMegabytes() << 20);
    }

    private Properties metadata() {
        Properties properties = new Properties();
        try (InputStream in = PaperRuntime.class.getClassLoader().getResourceAsStream("keel-paper.properties")) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException ignored) {
            // Fall back to the running server version below.
        }
        return properties;
    }

    private static String fallbackMinecraft() {
        try {
            return Bukkit.getMinecraftVersion();
        } catch (Throwable unavailable) {
            String version = Bukkit.getBukkitVersion();
            int dash = version.indexOf('-');
            return dash > 0 ? version.substring(0, dash) : version;
        }
    }

}
