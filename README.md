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

## Build it yourself

Relaxed AC is installed by building it from source. You need:

- **JDK 25** (for example [Adoptium Temurin 25](https://adoptium.net/temurin/releases/?version=25)).
- **Internet on the first build.** Gradle downloads the official Minecraft 26.2 server jar from Mojang, plus the Spigot and Velocity APIs, to compile against. Nothing from Mojang ends up in the jars.

```bash
git clone https://github.com/Chilexxx/Relaxed-AC.git
cd Relaxed-AC
./gradlew build
```

On Windows, use `gradlew.bat build`.

The build compiles everything and runs the automated tests, so a broken build fails instead of producing a broken plugin. It then puts the two plugin jars in **`release/`**:

| Jar | Install on |
|---|---|
| `release/RelaxedAC-Bukkit-<version>.jar` | every Paper / Spigot / Purpur / Folia server (`plugins/`) |
| `release/RelaxedAC-Velocity-<version>.jar` | the Velocity proxy (`plugins/`), only if you run a network |

For a faster build without the tests, run `./gradlew build -x test`. The tests (in `*/src/test/`) are never packed into the jars.

### Network setup (Velocity)

1. Start the proxy once with the Velocity jar. It generates a secret in `plugins/relaxedac/config.yml`.
2. Copy that secret into `network.secret` of every backend's `plugins/RelaxedAC/config.yml`, set `network.enabled: true` and give each backend its own `server-name`.
3. Restart the backends. Alerts are now relayed to staff in every zone, and violations follow players between zones.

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
