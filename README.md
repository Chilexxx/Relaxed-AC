# Relaxed AC

A prediction-based anticheat for **Minecraft 26.x** with an adaptive pattern engine (**Cortex**).

| Platform | Jar |
|---|---|
| Paper / Spigot / Purpur / Folia (26.x) | `RelaxedAC-Bukkit-<version>.jar` |
| Velocity 3.4+/4.x proxy | `RelaxedAC-Velocity-<version>.jar` |

> 🚧 **Work in progress.** This README is filled in as each system lands. See *Status* below.

## Design goals

- **Prediction engine.** Vanilla 26.x physics are re-implemented and every movement the client sends is checked against all inputs a legitimate client could have pressed. This covers walking, sprinting, sneaking, swimming, lava, elytra, knockback, cobwebs, bubble columns, climbing and vehicles: boats, horses, camels, pigs, striders and minecarts.
- **Asynchronous, multithreaded.** Movement and combat checks run on each player's Netty thread. Heavy analysis runs on a separate worker pool, and the main thread does almost nothing.
- **Per-player world replica.** Built from the chunk and block packets each player actually receives, so ghost blocks and fake blocks cause no false flags.
- **Lag compensation.** Ping/pong transactions mark exactly when the client received knockback, teleports, block changes, abilities, effects, attributes and entity positions.
- **Bedrock-aware.** Geyser/Floodgate players are detected and every check has a Bedrock policy, so Bedrock players aren't false-flagged.
- **Cortex adaptive engine.** Statistical pattern detection for x-ray (counterfactual tunnel replay test), autoclickers and aim. Staff feedback trains the model online.
- **Network-aware.** The Velocity module relays alerts across every zone and keeps player profiles across server switches, so hopping servers doesn't reset violation levels. It also adds proxy-level checks.

## Building

Requires JDK 25.

```bash
./gradlew build
```

Jars are written to `bukkit/build/libs` and `velocity/build/libs`. The build downloads the official Mojang server jar to compile against, so no mappings or dev bundles are needed.

## Status

- [ ] Packet layer + world replica
- [ ] Latency compensation
- [ ] Prediction engine (player)
- [ ] Prediction engine (vehicles)
- [ ] Combat checks
- [ ] World / interaction checks
- [ ] Cortex (x-ray, clicks, aim)
- [ ] Velocity module
- [ ] Network test report
