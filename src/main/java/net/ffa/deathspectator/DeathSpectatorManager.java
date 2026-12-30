package net.ffa.deathspectator;

import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.scheduler.BukkitTask;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Runs the flow: death -> spectator -> countdown -> /spawn (as console) -> survival.
 *
 * State lives in two places:
 *  - Memory: running countdowns and spawn checks. These are lost on restart.
 *  - The player's PersistentDataContainer: a "pending return" flag saved with the
 *    player's data. A restart or disconnect therefore resumes the flow on the next join.
 */
public final class DeathSpectatorManager {

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final long TICKS_PER_SECOND = 20L;
    /** How long to wait for the spawn teleport before giving up and restoring survival. */
    private static final long SPAWN_TIMEOUT_TICKS = 5L * TICKS_PER_SECOND;
    /** Short delay after a teleport event so the position has actually changed. */
    private static final long TELEPORT_VERIFY_DELAY_TICKS = 2L;

    private final FFADeathSpectatorPlugin plugin;
    private final NamespacedKey pendingKey;

    /** One countdown per player at most. */
    private final Map<UUID, Countdown> countdowns = new HashMap<>();
    /** Players whose /spawn was dispatched and who are waiting for the teleport. */
    private final Map<UUID, BukkitTask> spawnTimeouts = new HashMap<>();
    /** Players whose countdown ended while they were still on the death screen. */
    private final Set<UUID> waitingForRespawn = new HashSet<>();

    public DeathSpectatorManager(FFADeathSpectatorPlugin plugin) {
        this.plugin = plugin;
        this.pendingKey = new NamespacedKey(plugin, "pending-return");
    }

    // ------------------------------------------------------------------
    // Entry points called by the listener
    // ------------------------------------------------------------------

    public void onDeath(Player player) {
        player.getPersistentDataContainer().set(pendingKey, PersistentDataType.BOOLEAN, true);

        // Switch to spectator one tick later, after the death event has finished.
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (player.isOnline()) {
                player.setGameMode(GameMode.SPECTATOR);
            }
        });

        startCountdown(player);
    }

    public void onRespawn(Player player) {
        if (!isPending(player)) {
            return;
        }
        final UUID id = player.getUniqueId();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !isPending(player)) {
                return;
            }
            player.setGameMode(GameMode.SPECTATOR);
            // The countdown ended while the player was dead. Now that they are alive, send them to spawn.
            if (waitingForRespawn.remove(id)) {
                finishReturn(player);
            }
        });
    }

    public void onQuit(Player player) {
        UUID id = player.getUniqueId();
        cancelCountdown(id);
        waitingForRespawn.remove(id);
        cancelSpawnTimeout(id);
        // The pending flag is left set on purpose, so the flow resumes on the next join.
    }

    public void onTeleport(Player player) {
        UUID id = player.getUniqueId();
        if (!spawnTimeouts.containsKey(id)) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> completeReturn(id, true), TELEPORT_VERIFY_DELAY_TICKS);
    }

    /** Resumes the flow if the player was in the middle of it (on join, on /reload, or after a restart). */
    public void resumeIfPending(Player player) {
        if (!isPending(player)) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !isPending(player)) {
                return;
            }
            player.setGameMode(GameMode.SPECTATOR);
            startCountdown(player);
        });
    }

    public void shutdown() {
        for (Countdown countdown : countdowns.values()) {
            countdown.task.cancel();
        }
        countdowns.clear();

        for (BukkitTask task : spawnTimeouts.values()) {
            task.cancel();
        }
        spawnTimeouts.clear();
        waitingForRespawn.clear();
    }

    // ------------------------------------------------------------------
    // Countdown
    // ------------------------------------------------------------------

    private void startCountdown(Player player) {
        UUID id = player.getUniqueId();
        cancelCountdown(id);
        waitingForRespawn.remove(id);
        cancelSpawnTimeout(id);

        int total = Math.max(0, plugin.getConfig().getInt("spectator-time", 5));
        Countdown countdown = new Countdown(total);
        countdown.task = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(id), 0L, TICKS_PER_SECOND);
        countdowns.put(id, countdown);
    }

    private void tick(UUID id) {
        Countdown countdown = countdowns.get(id);
        if (countdown == null) {
            return;
        }

        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            // Went offline. onQuit normally handles this, so this is only a safety net.
            cancelCountdown(id);
            return;
        }

        if (countdown.remaining <= 0) {
            countdowns.remove(id);
            countdown.task.cancel();

            if (player.getHealth() <= 0) {
                // Still on the death screen. Wait for the respawn before teleporting.
                waitingForRespawn.add(id);
            } else {
                finishReturn(player);
            }
            return;
        }

        if (plugin.getConfig().getBoolean("enable-countdown", true)) {
            boolean first = countdown.remaining == countdown.total;
            sendActionBar(player, first ? "messages.death" : "messages.countdown", countdown.remaining);
        }
        countdown.remaining--;
    }

    private void cancelCountdown(UUID id) {
        Countdown countdown = countdowns.remove(id);
        if (countdown != null) {
            countdown.task.cancel();
        }
    }

    // ------------------------------------------------------------------
    // Spawn and return to survival
    // ------------------------------------------------------------------

    private void finishReturn(Player player) {
        UUID id = player.getUniqueId();
        if (spawnTimeouts.containsKey(id)) {
            return; // already sent to spawn and waiting for the teleport
        }

        spawnTimeouts.put(id, Bukkit.getScheduler().runTaskLater(
                plugin, () -> completeReturn(id, false), SPAWN_TIMEOUT_TICKS));

        boolean executed = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), buildSpawnCommand(player.getName()));
        if (!executed) {
            plugin.getLogger().warning("Spawn command not found: " + buildSpawnCommand(player.getName()));
            completeReturn(id, false);
        }
    }

    /**
     * Ends the flow. success = true when the teleport was seen, false on timeout or failure.
     * Either way the player is not left stuck in spectator.
     */
    private void completeReturn(UUID id, boolean success) {
        BukkitTask timeout = spawnTimeouts.remove(id);
        if (timeout == null) {
            return; // already completed
        }
        timeout.cancel();

        Player player = Bukkit.getPlayer(id);
        if (player == null) {
            return; // offline. The flag stays and the flow resumes on the next join.
        }

        if (plugin.getConfig().getBoolean("return-to-survival", true)) {
            player.setGameMode(GameMode.SURVIVAL);
        }
        player.getPersistentDataContainer().remove(pendingKey);

        if (success) {
            sendChat(player, "messages.returned");
        } else {
            plugin.getLogger().warning(player.getName()
                    + " did not reach spawn after the spawn command. Restoring their gamemode.");
            sendChat(player, "messages.spawn-failed");
        }
    }

    private void cancelSpawnTimeout(UUID id) {
        BukkitTask task = spawnTimeouts.remove(id);
        if (task != null) {
            task.cancel();
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private boolean isPending(Player player) {
        return player.getPersistentDataContainer().has(pendingKey, PersistentDataType.BOOLEAN);
    }

    private String buildSpawnCommand(String playerName) {
        String base = plugin.getConfig().getString("spawn-command", "spawn").trim();
        if (base.startsWith("/")) {
            base = base.substring(1);
        }
        return base.contains("{player}")
                ? base.replace("{player}", playerName)
                : base + " " + playerName;
    }

    private void sendActionBar(Player player, String path, int seconds) {
        String raw = plugin.getConfig().getString(path, "");
        if (raw == null || raw.isEmpty()) {
            return;
        }
        player.sendActionBar(LEGACY.deserialize(raw.replace("{seconds}", String.valueOf(seconds))));
    }

    private void sendChat(Player player, String path) {
        String raw = plugin.getConfig().getString(path, "");
        if (raw == null || raw.isEmpty()) {
            return;
        }
        player.sendMessage(LEGACY.deserialize(raw));
    }

    private static final class Countdown {
        final int total;
        int remaining;
        BukkitTask task;

        Countdown(int total) {
            this.total = total;
            this.remaining = total;
        }
    }
}
