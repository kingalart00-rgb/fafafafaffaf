package net.ffa.deathspectator;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

public final class FFADeathSpectatorPlugin extends JavaPlugin {

    private DeathSpectatorManager manager;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        manager = new DeathSpectatorManager(this);
        getServer().getPluginManager().registerEvents(new DeathSpectatorListener(manager), this);

        // Resume the flow for players already online (e.g. after /reload).
        for (Player player : Bukkit.getOnlinePlayers()) {
            manager.resumeIfPending(player);
        }

        getLogger().info("FFADeathSpectator enabled.");
    }

    @Override
    public void onDisable() {
        if (manager != null) {
            manager.shutdown();
        }
    }
}
