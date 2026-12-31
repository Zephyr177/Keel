package dev.keel.paper;

import dev.keel.core.log.KeelLog;
import org.bukkit.command.PluginCommand;
import org.bukkit.plugin.java.JavaPlugin;

/** Paper and Folia plugin entrypoint. */
public final class KeelPaperPlugin extends JavaPlugin {
    private PaperRuntime runtime;
    private PaperNetwork network;
    private PaperTraffic traffic;

    @Override
    public void onEnable() {
        try {
            runtime = new PaperRuntime(this);
            runtime.initialize();
            network = new PaperNetwork(this, runtime);
            network.start();
            getServer().getPluginManager().registerEvents(network.loginListener(), this);
            traffic = new PaperTraffic(this, network);
            traffic.start();
            PluginCommand command = getCommand("keel");
            if (command != null) command.setExecutor(new PaperCommands(network, runtime));
            KeelLog.info("Keel Paper plugin enabled for Minecraft " + runtime.minecraft()
                    + " (api " + runtime.apiVersion() + ")");
        } catch (Throwable error) {
            getLogger().severe("Keel could not start: " + error);
            error.printStackTrace();
            if (network != null) network.stop();
            if (runtime != null) runtime.close();
        }
    }

    @Override
    public void onDisable() {
        if (traffic != null) traffic.stop();
        if (network != null) network.stop();
        if (runtime != null) runtime.close();
    }
}
