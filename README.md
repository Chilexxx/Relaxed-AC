# Relaxed AC

A prediction-based anticheat for **Minecraft 26.x** with an adaptive pattern engine (**Cortex**).

| Platform | Jar |
|---|---|
| Paper / Spigot / Purpur / Folia (26.x) | `RelaxedAC-Bukkit-<version>.jar` |
| Velocity 3.4+/4.x proxy | `RelaxedAC-Velocity-<version>.jar` |

> **Work in progress.** RelaxedAC can be downloaded and works, but it is still being built and tested: it has only run on a small test server so far, and the newest parts are still being tested in game. See [Status](#status).

## Install

1. Download the jar from the [Releases page](https://github.com/Chilexxx/Relaxed-AC/releases).
2. Put `RelaxedAC-Bukkit-<version>.jar` in the `plugins` folder of your server and restart it.
3. Use `/rac settings` in game to choose how strict it is.

Only for networks: put `RelaxedAC-Velocity-<version>.jar` in the `plugins` folder of the Velocity proxy too, and follow [Network setup](#network-setup-velocity).

It does not ban anybody on its own. Watch the alerts for a while before you let it punish players.

## Features

- **Prediction engine.** Vanilla 26.x physics are re-implemented and every movement the client sends is checked against all inputs a legitimate client could have pressed. This covers walking, sprinting, sneaking, swimming, lava, elytra, knockback, cobwebs, bubble columns, climbing and vehicles: boats, horses, camels, pigs, striders and minecarts.
- **Asynchronous, multithreaded.** Movement and combat checks run on each player's Netty thread. Heavy analysis runs on a separate worker pool, and the main thread does almost nothing.
- **Per-player world replica.** Built from the chunk and block packets each player actually receives, so ghost blocks and fake blocks cause no false flags. Chunks are kept the way the client keeps them (same storage, same rules for when a chunk is dropped), so the replica has terrain exactly when the client has it, also right after a teleport far away and back. Blocks the player places are in the replica from the click on, as on the client, so the movement of that very tick already stands on them.
- **Lag compensation.** Ping/pong transactions mark exactly when the client received knockback, teleports, block changes, abilities, effects, attributes and entity positions.
- **Bedrock-aware.** Geyser/Floodgate players are detected and judged by rules of their own, because the exact Java rules do not fit their game.
- **Cortex adaptive engine.** Statistical pattern detection for x-ray (counterfactual tunnel replay test), autoclickers and aim. Staff feedback trains the model online.
- **Flag replays.** The seconds before an alert, and everything after it for as long as the player keeps flagging (flags less than 10 s apart are one clip, up to 5 minutes), are saved as a small clip, and staff can watch them in game: a ghost of the player, with its own skin and gear, walks, looks, swings, blocks, digs, places and drops exactly as the server saw it, with the flags appearing at the moment they happened. The players near it (the one it fought, for example) are in the replay too. Staff watch with a free camera (fly anywhere, through walls) or through the player's own eyes, while for everyone else they keep standing where they were. Only the viewer sees any of it (packets only, no real entity). Clips take a few KB each, and the folder is kept under `replay.max-mb` (50 MB by default) and `replay.keep-days`, deleting the oldest first.
- **API for other plugins.** Listen to flags, cancel them, or let a player do one thing (fly, speed, ...) for a while, for example while your plugin launches them. See [API](#api).
- **Network-aware.** The Velocity module relays alerts across every zone and keeps player profiles across server switches, so hopping servers doesn't reset violation levels. It also adds proxy-level checks.

## Build it yourself

Only needed if you want to change the code. You need:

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

## Commands

| Command | What it does |
|---|---|
| `/rac alerts` | Toggle flag alerts for yourself. A player that keeps flagging gets one line every few seconds, not one per flag ("Fly +4 more x45"; hover lists every kind). Clicking an alert teleports you there with `/tp` |
| `/rac info <player>` | Client, ping, what the player flags for and how sure it is (the console also gets the technical numbers) |
| `/rac cortex <player>` | Per kind of cheat: looks normal, strange, or cheating (the console gets the p-values and evidence) |
| `/rac history` | GUI: everyone who flagged in the last 1/3/7/30 days → per-check overview → timeline of every flag (zone, VL, details, ping, and the client they used at that moment) |
| `/rac history <player> [days] [chat]` | Same for one player (GUI in game, text in console). The flags one replay shows are one item, named after what it most likely was (a flight is "Fly +5 more", not its AirJump and TinyMove). Left click teleports there (`/tp`), right click plays the replay, Shift-click marks it "looking into" / "handled" (with your name, for the other staff). The spyglass lists every replay of the player |
| `/rac review <player> <looking\|handled\|clear>` | Mark all of a player's flags at once (the replay's end has buttons for its own flags) |
| `/rac replay <player> [n] [speed]` | List a player's replays with their length and whether staff handled them (click one), or play number n, e.g. at speed 0.5. You start next to the player, facing it. `/rac replay pov` switches between the free camera (through walls) and first person, `/rac replay stop` ends it |
| `/rac settings` | GUI: turn checks on/off, choose alert/setback/punish thresholds, Bedrock policy, heuristic sensitivity, presets. Applied live, saved to config.yml |
| `/rac verdict <player> cheater\|legit` | Staff ruling after a review. Teaches the heuristics in small, capped steps (needs `relaxedac.verdict.self` to use on yourself) |
| `/rac calibration` | Heuristic calibration progress |
| `/rac exempt <player>`, `/rac perf`, `/rac reload` | Admin tools (`/rac perf` shows the anticheat's own memory and CPU use) |

Permissions: `relaxedac.admin` (all commands), `relaxedac.alerts` (receive alerts), `relaxedac.verdict.self`.

## Letting players do what they are allowed to do

Nobody is flagged for something your server lets them do. Give the permission with LuckPerms (or any permission
plugin); with LuckPerms the change applies the moment you make it, otherwise within a few seconds.

| Permission | Effect |
|---|---|
| `relaxedac.bypass` | Not checked at all (`relaxedac.exempt` still works) |
| `relaxedac.bypass.<check>` | One check off, e.g. `relaxedac.bypass.timer`, `relaxedac.bypass.reach` |
| `relaxedac.allow.<behaviour>` | One behaviour allowed across every check that would flag it: `fly`, `speed`, `step`, `noslow`, `knockback`, `nofall`, `timer`, `vehicle`, `edgejump`, `reach`, `killaura`, `criticals`, `autoclicker`, `aim`, `fastbreak`, `nuker`, `build`, `xray`, `inventory`, `packets`, `autofish`, `bot`, `freecam` |
| `relaxedac.allow.movement` / `.combat` / `.world` | The whole group |

`essentials.fly`, `cmi.command.fly`, `essentials.speed` and `cmi.command.speed` count as `allow.fly` / `allow.speed`
out of the box; add your own permission names under `permissions.allow` in config.yml. Being op or holding `*`
does not count (set `permissions.ignore-wildcard-permissions: false` if you want `*` to count). `/rac info <player>`
shows what a player is currently allowed.

## How it decides

- **Exact checks** never guess. Movement is predicted 1:1 with the vanilla 26.2 client code. Combat and block interactions are replayed with the client's own crosshair raycast. The point a client says it clicked must be the point where that ray meets the block: a vanilla client is within 0.00000003 blocks of it, a scaffold that computes its own aim is not. Packets are checked against what the vanilla client is able to send at all (order inside a tick, duplicates, actions with a screen open, X-Carry, timer against our own transaction clock, held or reordered replies, a click on an entity and on a block in the same tick, an offhand swap or item drop after a click, a sprint that starts without the sprint key or a double tap, a teleport that was read but not accepted). These flag from minute one, need no calibration, and network lag cannot trigger them.
- **Things the server cannot know exactly are bounded, not waved through.** Where a mob, a shulker lid, a block change still in flight or another entity might be in the way, the player may be held up by it (stop short on an axis, step onto it), but never gains movement from it: a small budget covers only what such an obstacle could explain, so flying or speeding next to mobs, shulker boxes or freshly placed blocks is judged like anywhere else. The same holds for vehicles. A resource-pack prompt does not pause the timer check (the vanilla client catches up at most 10 ticks per frame).
- **The client's view is tracked, not the server's.** Hitboxes follow the state the client was sent (slime and phantom size, babies, poses, shulker lids, item frames and paintings on their wall, dragon parts), collisions follow the voxel grid of each block shape (a snow layer or an anvil that appears inside the player), pistons move the player along their axis, and the item in the hand or on the feet is whatever the client may hold at that moment (the slot packet it was sent, its own click the server has not seen yet), not what the server had a tick ago.
- **Packet floods** are cut off before they cost the server anything: `flood-guard` in `config.yml` (default 1500 packets a second for 3 seconds, or 8x that in a single second) closes the connection. Paper and most proxies have their own limiter in front of this; the guard is there for setups that have none.
- **Heuristics (Cortex)** look for patterns a human practically never produces: x-ray mining paths, autoclicker timing, aimbot rotations, auto-fishing, pathing and mining bots such as Baritone (yaw that twitches every tick while the pitch never moves, digs that start exactly on a block or face centre, re-aims that take a single tick, rotation or key sequences that repeat tick for tick, a lever or button pressed on a fixed timer), scaffolds that aim and click like a player (a bridge built at walking pace without sneaking where every block is the only click made, a tower clicked on the same tick of every jump), edge-jump parkour, freecam interactions and fake-lag rhythms. They calibrate to each server for 48 hours (logging what they *would* flag), only flag on overwhelming statistical evidence, and never punish on their own by default.
- **It flags; it does not punish.** A flag alerts staff, goes into the history, and the cheated action is undone (set back or cancelled). Nothing bans automatically, anywhere: bans are a staff decision (`/racn ban`). The only automatic removals are kicks: a blocklisted client brand on the proxy (`action: kick`, can be set to `alert`) and a packet flood. `punish-commands` exist for servers that want their own kick or notification command at a violation level, and are off by default.
- **Bedrock (Geyser/Floodgate)** and clients joining through a protocol translator (ViaVersion on the backend or proxy) get lenient envelope checks instead of 1:1 prediction, to avoid false flags.
- **ClientGuard** (optional): when installed, every flag records which client the player was using at that moment (Vanilla, modded, or a recognised cheat client).

## API

Add the Relaxed AC jar as a `compileOnly` dependency and `softdepend: [RelaxedAC]` in your plugin.yml.

```java
import dev.relaxedac.api.RelaxedACApi;
import dev.relaxedac.api.RelaxedACFlagEvent;

// let a player fly and move fast for 5 seconds after your launch pad throws them
RelaxedACApi.allow(player, this, 5000, "fly", "speed");
// or exempt them from every check for a moment
RelaxedACApi.exempt(player, this, 2000);
// take your grants back early
RelaxedACApi.clear(player, this);

@EventHandler
public void onFlag(RelaxedACFlagEvent e) {   // fired off the main thread
    if (myMinigame.isInLobby(e.getUniqueId())) e.setCancelled(true);   // no alert, no history, no replay, no punishment
    getLogger().info(e.getPlayerName() + " flagged " + e.getCheck() + " (" + e.getType() + "), " + e.getCertainty());
}
```

Grants are per plugin and end by themselves (`0` = until cleared). `RelaxedACApi.behaviours()` lists the names you can allow. `getViolationLevel`, `isBedrock` and `getClient` read a player's state.

## Status

**Work in progress.** Developed and tested on Minecraft 26.2. New parts are still being added and tested, so settings and alerts can still change.

Tested:
- Normal play and common cheats (such as scaffold, kill aura, reach, spider and fly), in game with real Java and Bedrock clients and with test bots
- Loading and running on Paper, Spigot and Folia

Still being tested:
- The newest checks: AutoTool, AutoTotem, AutoArmor, chest stealer, Surround, BedAura/AnchorAura, autoclicker, Triggerbot and BowAimbot
- The anticheat's own ore and gear hiding (without Paper's anti-xray), and Cortex's x-ray alerts that name what was x-rayed for
- The on/off switches for every part of a check in `/rac settings`
- Flag replays on Folia and on a network (a replay plays on the server where the flag happened)

Not tested yet:
- A busy server with many real players
- Every cheat client and every setting they have

Found a false flag or a cheat that gets through? Open an [issue](https://github.com/Chilexxx/Relaxed-AC/issues) with the alert text and what the player was doing.

## License

Free to use on your own servers; no re-uploading, selling or reusing the code without permission. See [LICENSE](LICENSE).
