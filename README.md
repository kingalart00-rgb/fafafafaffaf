# FFA Death Spectator

Paper 1.21.11 plugin (Java 21). When a player dies:

1. The player switches to SPECTATOR.
2. A countdown runs for `spectator-time` seconds, shown on the action bar.
3. The plugin runs `spawn-command` as CONSOLE for that player.
4. Once the teleport is confirmed, the player returns to SURVIVAL.

Drops and XP are not touched.

## Build

```
mvn clean package
```

Output: `target/FFADeathSpectator.jar`

Requires JDK 21 and Maven. The first build downloads Paper API from `repo.papermc.io`.

## Install

1. Put `FFADeathSpectator.jar` in the server's `plugins/` folder.
2. Restart the server. `plugins/FFADeathSpectator/config.yml` is created.
3. Edit the config and run `/reload` or restart again.

## Config

See `src/main/resources/config.yml`. Every option has a comment.

## Notes

- `spawn-command: "spawn"` runs `spawn <playername>` as console. EssentialsX supports a player argument for `/spawn`. If your spawn command does not accept a player name, use `{player}` in the config to control where it goes, or set it to a command that works without one.
- If the spawn command doesn't teleport the player within 5 seconds, the plugin still restores SURVIVAL and sends `messages.spawn-failed`, so the player is not stuck in spectator.
- If the player leaves during the countdown, the flow resumes the next time they join. This also works after a server restart.
