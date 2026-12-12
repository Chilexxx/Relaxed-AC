# Cortex — behavioural analysis engine

Package `dev.relaxedac.common.cortex` (pure Java 21, no platform dependencies). Cortex finds cheating
*patterns* that single-packet checks cannot see: x-ray, auto-clickers, aim assist / aimbot / killaura
rotations, auto-fishing, auto-mining bots, auto-parkour edge jumping and freecam/ESP-guided interactions.

The design goal is **no false positives**. Every detector is a hypothesis test with a stated null
("a human could do this"), a pre-registered sub-test and a p-value (or anytime-valid p-equivalent). A
finding needs **all** of the following:

1. Enough data: minimum trials, hits and sessions per detector.
2. Statistical significance at `flagP` (default **1e-6**, stricter than the ~1e-4 rule of thumb).
3. Combiner confidence of at least `minConfidence`. The learned model can veto a finding, but it can never
   create one.
4. Cooldown and re-flag rules: the next finding for the same detector needs a p-value 10× smaller.

## 1. Wiring

```java
CortexConfig cfg = new CortexConfig();
List<String> unknown = cfg.apply(section);           // Map<String,?>; returns keys it did not recognise
CortexEngine engine = new CortexEngine(cfg);         // one per server (thread-safe)
engine.loadState(dataDir.resolve("cortex-engine.bin"));            // async, at startup

PlayerProfile saved = CortexEngine.loadProfile(dir, uuid);         // async thread (may be null)
PlayerCortex pc = saved != null ? engine.newPlayer(saved) : engine.newPlayer(uuid);
pc.setBedrock(isGeyser);
pc.onJoin(System.currentTimeMillis());
pc.importNetwork(load.suspicion(), load.checkVl(), load.xrayChiSquare(), load.xrayTrials(), load.combatScore());
// ... events (section 2) ...
for (Finding f : pc.drainFindings()) alerts.flag(f.check(), f.type(), f.vl(), f.details());
// quit:
pc.onQuit();
PlayerProfile snapshot = pc.exportProfile();         // on the player's thread: deep copy
async(() -> CortexEngine.saveProfile(dir, snapshot));
NetProfile n = pc.networkSnapshot();                 // → ProfileSync
```

### Threads

* **`PlayerCortex` is not thread-safe.** All calls for one player must be serialised, for example on that
  player's Netty channel thread or a per-player serial executor. Different players may run in parallel.
* **`CortexEngine`** is thread-safe. This covers its config (volatile, replaced by `reload`), its population
  baselines (`ConcurrentHashMap` with per-entry locks) and its combiner model (copy-on-write weights,
  synchronised training).
* Nothing on the event path does IO or blocks. `saveState`, `loadState`, `saveProfile` and `loadProfile`
  do file IO: call them from an async thread. Writes are atomic (temp file, then move).
* **X-ray probe plans** must be filled where block reads are legal:
  * Paper: the main thread.
  * Folia: the region that owns `plan.anchorX()/anchorZ()`. All candidates lie within `xrayMaxRadius`
    (default 96) plus the tunnel extent of the anchor.

  `fill(probe, budgetNanos)` is resumable, so call it once per tick with a small budget (0.5–2 ms) until it
  returns `true`. Then call `pc.evaluateXray(plan)` on the player's thread.

### Units

| Event | Time | Angles | Distances |
|---|---|---|---|
| `onRotation`, `onSwing`, `onAttack` | **client ticks** (count of tick-end / movement packets) | degrees | blocks |
| everything else | `System.nanoTime()` | degrees | blocks |
| `onJoin`, wall clock | `System.currentTimeMillis()` | | |

Client ticks are used for click, rotation and attack timing because the vanilla client handles input once
per client tick. Server arrival times only add network jitter.

## 2. Events

| Call | When | Notes |
|---|---|---|
| `onJoin(wallMillis)` | join | activity pattern |
| `onQuit()` | quit | closes the mining session (a queued plan may still be probed and evaluated), flushes features, contributes population rates |
| `onRotation(tick, yaw, pitch, flags)` | every client tick without a combat target | `flags`: `FORCED` (teleport/look-at/respawn: never evidence), `DIGGING` (START_DESTROY…STOP/ABORT), `VEHICLE` |
| `onRotation(tick, yaw, pitch, flags, targetId, yawErr, pitchErr, hitboxRadius)` | every client tick | Target = the entity last attacked within 6 blocks during the last 3 s, else the entity nearest the crosshair within 4.5 blocks and 30°. `yawErr` = wrapped (target-centre yaw − player yaw), `pitchErr` likewise. `hitboxRadius` ≈ `atan(0.3/dist)` in degrees. Use NaN when unknown. Raw (unwrapped) yaw as sent. |
| `onSwing(tick)` | arm-swing packet that is a click | **Drop swings while digging a block** (between START_DESTROY and STOP/ABORT the client swings every tick). |
| `onAttack(tick, targetId, yawErr, pitchErr, reach, hitboxHit)` | INTERACT/ATTACK | `hitboxHit` = the ray from the sent rotation intersects the lag-compensated, expanded hitbox |
| `onBlockBreak(BlockBreak)` | BlockBreakEvent (survival/adventure only) | `faces = BlockClass.describeFaces(probe, x, y, z)` **before the block is removed**. `centerAngleError` = angle between look vector and eye→block centre at dig start, NaN if unknown. Skip player-placed blocks if known. |
| `onFishCast(nanos)` | bobber launched | |
| `onFishBite(nanos)` | server-side bite (bobber pulled under) | |
| `onFishReel(nanos, rttMillis)` | reel-in use packet | latest RTT, or −1 |
| `onJump(JumpSample)` | a jump from the ground | `walkOffTicks`: had the player not jumped, in how many ticks the box would have left its support (0 = this tick; 3+ = no drop nearby). From the movement simulation. |
| `onInteraction(Interaction)` | break start, place, container open, entity attack/interact, block use | `lineOfSight` must be generous: true if **any** of the target's centre, face centres or corners is visible from the server-side eye, ignoring transparent blocks. `bodyStationary` = position unchanged for ≥ 20 ticks. `targetHidden` = container not visible from any position during the last 60 s (false if unknown). |
| `pollXrayPlan(nanoNow)` | every few seconds | closes a session idle for `xraySessionGapMillis` and returns the next plan (or null) |
| `endMiningSession()` | optional | force-close the current session (e.g. teleport, world change) |

**Bedrock players** (`setBedrock(true)`): the input-device-dependent detectors (clicks, aim, bot rotations,
edge jump) are disabled. X-ray, auto-fish and freecam still run.

### Block classes (`BlockClass`)

`UNKNOWN 0, AIR 1, CAVE_AIR 2, FLUID 3, STONE 4, OTHER 5, COAL 10, COPPER 11, IRON 12, GOLD 13,
REDSTONE 14, LAPIS 15, EMERALD 16, DIAMOND 17, ANCIENT_DEBRIS 18, NETHER_GOLD 19, NETHER_QUARTZ 20,
CONTAINER 30, SPAWNER 31`. Deepslate variants map to the same ore class.

* `STONE` covers every natural, solid, ore-host block: stone, deepslate, tuff, granite, diorite,
  andesite, netherrack, basalt, blackstone, end stone, dirt, gravel and similar.
* `OTHER` covers anything placed or structural.
* `BlockClass.fromKey("minecraft:deepslate_diamond_ore")` maps namespaced keys to these classes.
* `EXPOSED = 0x80` may be OR-ed onto ore codes. It means the block touches air, cave air or fluid on some
  face, so it was visible.
* `BlockProbe.classify(x, y, z)` **must return `UNKNOWN` for unloaded or not-owned chunks and must never load
  a chunk**. Candidates containing UNKNOWN are discarded, so this costs power, never validity.

## 3. Detectors

All p-values below are one-sided. Sub-tests within a detector are Bonferroni-combined. Bernoulli
sub-tests use an anytime-valid mixture likelihood-ratio e-process against "hit rate ≤ r₀" (uniform prior
on (r₀, 1], `p = min(1, 1/E)`), so evaluating after every event never inflates the error rate (Ville's
inequality). Differential sub-tests use r₀ = max(floor, Wilson 99.95 % upper bound of the player's own
baseline rate).

Null rates are conservative priors. **Population adaptation only raises them**: r₀ = max(prior, population
mean + 4·sd of per-player rates), using players that are not suspected, once there are ≥ 50 players.
Players with suspicion ≥ `suspectedThreshold`, or any detector p ≤ `suspectedP`, or a staff
`verdict(true)` never feed baselines.

| Detector (`Finding.type`) | Evidence | Trigger sub-tests | Supporting only |
|---|---|---|---|
| **Xray** | counterfactual tunnel replay (below) | Fisher over sessions; e-CUSUM | ore rate vs population per Y band (z), branch regularity, beeline into ore, time to first valuable, ores first seen exposed |
| **AutoClicker** | in-burst inter-click delays (ticks), windows of 100 | per window "machine tell": sd ≤ 0.3 ticks, or every 16+ click burst inside a narrow band around its fitted period without pauses (null rate 0.25). Separate even-tempo test (no double-clicks/pauses, flat dispersion: butterfly/jitter simulators) judged against the server's own players' rate (mean + 4·sd, floor 0.35); silent until 30 players are measured. | cps, skew, kurtosis, entropy, duplicates, lag-1 autocorrelation |
| **Aim** | per-tick rotation plus target error | `LOCK` (per 40 ticks tracking a target moving ≥ 1°/tick: median error ≤ 8 % of the hitbox angular radius **and** ≤ 0.6°; null 0.15), `SNAP` (acquisition from ≥ 15° landing ≤ 0.35° in one ≥ 10° rotation; null 0.10), `FLICK` (attack bracketed by a ≥ 10° rotation and its reversal within 15 %; null 0.05), `ATTACK_ROT` (per 60 engaged ticks: rotates on ≥ 80 % of attack ticks but ≤ 10 % of other ticks; null 0.10), `SWITCH` (attacks on targets ≥ 40° apart within 2 ticks; null 0.20), `OFFGRID` (10-tick segments with deltas off the player's own mouse-sensitivity grid, engaged vs no-target; floor 0.10) | zero-pitch tracking, constant angular velocity, engaged-acceleration kurtosis, hitbox misses |
| **KillAura** | per-tick rotation magnitude around attacks on newly chosen targets, attack/swing ticks with the held item's charge time, movement keys | `impulse` (per acquisition: within 10 ticks before the attack one tick turns ≥ 10° after a tick of ≤ 25 % of that, and the next tick is no faster: the turn starts at full speed; null 0.25), `cooldown` (attacks within −2..+3 ticks of full charge that land exactly on it; null 0.55), `moveFix` (5-tick turns ≥ 60° with keys held where the keys change and the world direction they push in never drifts > 50°: keys re-mapped to a silent yaw; null 0.10), `noRepeat` (10 pairs of fight turns in a row that are at most one mouse count apart, none exactly equal; a hand repeats a step in a third of them or more; null 0.05). Mean of e-values. | `stall` (exact zero rotation between two ≥ 5° ticks; < 20 fps clients do it too) |
| **CrystalAura** | the same, for hits on end crystals only | `jump` (hits with a turn ≥ 5° where all of it is one tick between two still ones; null 0.15; recorded 34/51 for an aura, 0/42 for a hand), and `impulse`, `moveFix`, `noRepeat` as above with their own counts. Mean of e-values. | `stall` |
| **AutoFish** | reel − bite, corrected by the min of the last 8 RTTs (favours the player) | `fast` (< 80 ms, null 0.25), `const` (robust SD of 12 reactions < 15 ms, null 0.08), `recast` (robust SD of recast delay < 30 ms, null 0.10), `flatTurn` (a turn of ≥ 3° of yaw out of ≥ 20 still ticks while fishing that ends at exactly the pitch it started from: an anti-AFK nudge; null 0.12) | stillness while fishing |
| **Bot** | dig start aim, per-tick rotation and movement keys, dig/place events | `CENTER` (dig start ≤ 0.5° from block centre, null 0.08), `OFFGRID` (off-grid rotations while digging vs not), `yawJitter` (yaw twitches back and forth nearly every tick while the pitch never moves, null 0.01), `autoWalk` (mouse players: 10 s of walking and turning without one pitch change, null 0.03), `targetLock` (dig starts exactly on the block centre or a face centre, null 0.03), `snap` (the whole re-aim between two targets takes one tick, null 0.08), `rotationRepeat` (rotation deltas are an exact periodic back-and-forth sequence, null 0.002), `inputRepeat` (movement keys repeat with tick-identical hold times, null 0.003), `combined` (≥ 3 weak signs in the same minute, null 0.01). Combined as the mean of the sub-tests' e-values (valid under any dependence, never weaker than Bonferroni). | identical break / place intervals, share of jitter windows at a 26° pitch, dig cadence CV, stillness while digging, repeated 8-step path segments, hours active per 24 h |
| **EdgeJump** | jumps with ≥ 3 ground ticks, speed ≥ 0.15, not sneaking, walk-off within 2 ticks | hit = jumped on the last possible tick (`walkOffTicks == 0`), null 0.70 | — |
| **Freecam** | interactions | `noLos` (no line of sight and (stationary or ≥ 20° off); attacks need both), `offAngle` (in LOS but ≥ 60° off where the player looks); hits thinned to 1 per 2 s; null 0.08 | hidden containers opened |

### X-ray: counterfactual tunnel replay

A mining session is a run of breaks in one world:

* It splits when the gap exceeds 3 min or a break jumps more than 24 blocks.
* It closes at 256 blind-path blocks, on `onQuit`, on `endMiningSession()`, or via `pollXrayPlan(nanoNow)`.

When a session closes:

1. **Blind path P′**: stone broken by the player that was not within Chebyshev distance 2 of any ore already
   seen. This masks reactive digging (following a vein you can see).
2. **Shell S′**: the face neighbours of P′ that are not in P′.
3. **Actual score**: Σ class weight over *distinct veins* (26-connected) of ores first exposed blind by a
   P′ break. Ores that were already EXPOSED (caves) never count.
4. **Alternatives**: the same footprint (P′ ∪ S′), translated to random same-Y positions 24–96 blocks away.
   An alternative is discarded when:
   * its path is not all stone/ore (you cannot tunnel through air or structures),
   * its shell has UNKNOWN blocks,
   * it is more open than the real tunnel + 10 %, or
   * it overlaps the real tunnel.
5. **Session p = (1 + #{alternative score ≥ actual}) / (1 + N)**, with N up to 199 (at least 49).

Under H₀ ("the player had no information about hidden ores") the real start location is exchangeable with
the alternatives, because ore generation is horizontally stationary at a given Y. So p is super-uniform
*regardless of mining style*: strip mining, branch mining, staircase, random tunnels, stopping after a
diamond.

Sessions combine in two ways:

* **Fisher**: χ² = Σ −2 ln p over 2k degrees of freedom.
* **e-CUSUM**: e = κ·p^(κ−1), κ = 1/ln(N+1); W = max(0, W + ln e). Large wealth is mapped to a
  p-equivalent, which lets the test survive dilution by many honest sessions.

**Flag gate**:

* p ≤ `xrayFlagP` (1e-6),
* ≥ 3 sessions,
* ≥ 4 blind valuable veins (weight ≥ 0.25), and
* ≥ 2 sessions with p ≤ 0.01.

Weights (configurable):

| Class | Weight | Class | Weight |
|---|---|---|---|
| diamond | 1 | ancient debris | 1 |
| emerald | 0.6 | gold | 0.3 |
| lapis | 0.2 | redstone | 0.1 |
| iron | 0.05 | nether gold | 0.05 |
| copper | 0.02 | coal | 0.01 |
| quartz | 0.01 | containers, spawners | 0 (see TODO) |

**AFK fish farms**: the `fast` and `const` tests need bites (`onFishBite`) and reels. AFK farms that
hold use without reeling generate no catches and are not evidence. Stillness is reported but never
triggers.

## 4. Adaptive layer

* **`PopulationBaselines`** (engine-wide, persisted with `saveState`):
  * running stats per feature key, winsorised at ±6 sd after 100 samples;
  * fed only by players who are not suspected.
* **`PlayerProfile`** (per player, `toBytes()` / `fromBytes()`, magic `RCX1` v1) holds:
  * all Bernoulli and differential evidence, feature stats, x-ray totals, VL and last-flag data;
  * a 24 h activity bitmap;
  * imported network values.
* **`CortexModel`**: an online logistic combiner over 14 inputs:
  * a bias;
  * for each of the 7 detectors, −log₁₀ p capped at 12, divided by 6;
  * six supporting features (x-ray rate z, branch regularity, beeline, 24 h activity, constant-velocity z,
    hitbox-miss rate).
  * Prior weights are bias −4 and 5 per detector, so evidence drives the score. Suspicion crosses 0.5 near
    p ≈ 1.6e-5, and a finding at p = 1e-6 has confidence ≈ 0.73 before supporting features.
  * Staff `verdict(cheating)` trains one SGD step. The step is capped at 0.05 per weight, pulled 1 % back to
    the prior, and kept within hard bounds, so a few bad verdicts cannot make it trigger-happy.
  * `verdict(false)` also clears that player's accumulated evidence (it keeps trial counts).
* `suspicion()` = max(model prediction, imported network suspicion).

## 5. Network mapping (`NetMessage`)

`NetProfile networkSnapshot()` → `ProfileSync`:

| `ProfileSync` field | Source |
|---|---|
| `suspicion` | `suspicion()` |
| `checkVl` | `{"Cortex.<Type>": vl}` |
| `xrayChiSquare` | cumulative Fisher Σ −2 ln p |
| `xrayTrials` | cumulative sessions |
| `combatScore` | −log₁₀(2·min(p_click, p_aim)), capped at 30 |

All values are cumulative, because the proxy replaces the profile on each sync.

`ProfileLoad` → `importNetwork(suspicion, checkVl, xrayChiSquare, xrayTrials, combatScore)`:

* The x-ray Fisher totals are adopted only when the network has seen more sessions.
* VLs take the max.
* Imported totals **cannot satisfy the x-ray flag gate** on their own, because the vein and
  significant-session counts are local.

To carry full evidence between zones, extend `ProfileSync`/`ProfileLoad` with
`byte[] cortex = PlayerProfile.toBytes()`.

## 6. Configuration (`CortexConfig`, defaults)

Keys are field names matched ignoring case and `.-_`. For example, `xray.alternatives`,
`xray-alternatives` and `xrayAlternatives` are the same key.

* **General**
  * Switches: `enabled`, `xrayEnabled` … `freecamEnabled`, `killAuraEnabled`, `crystalAuraEnabled` (all true).
  * Kill aura: `auraImpulseWindowTicks 10`, `auraImpulseMinDeg 10`, `auraImpulseOnsetShare 0.25`, `auraReacquireTicks 40`, `auraImpulseNullRate 0.25` (10 trials / 6 hits), `auraCooldownNullRate 0.55` (30 / 20), `auraMoveFixTicks 5`, `auraMoveFixMinTurn 60`, `auraMoveFixToleranceDeg 50`, `auraMoveFixNullRate 0.10` (15 / 6).
  * `flagP 1e-6`, `minConfidence 0.5`, `findingCooldownMillis 120000`, `reflagFactor 0.1`.
  * `suspectedThreshold 0.2`, `suspectedP 1e-3`, `populationMinPlayers 50`, `populationSdMult 4`.
  * `learningRate 0.02`, `maxWeightStep 0.05`, `weightPull 0.01`.
  * `vlXray 10`, other detectors 5. The finding VL is the detector VL × confidence.
* **Xray**
  * `xrayAlternatives 199`, `xrayMinAlternatives 49`, `xrayOversample 1.4`.
  * `xrayMinRadius 24`, `xrayMaxRadius 96`, `xrayMaxPlanPositions 400000`.
  * `xrayMinPathBlocks 40`, `xrayMaxPathBlocks 256`, `xraySessionGapMillis 180000`, `xraySessionMaxJump 24`.
  * `xrayMaskRadius 2`, `xrayOpenTolerance 0.10`, `xrayMaxPendingPlans 4`.
  * `xrayFlagP 1e-6`, `xrayEThreshold 1e8`, `xrayMinSessions 3`, `xrayMinSignificantSessions 2`.
  * `xrayMinValuableVeins 4`, `xrayValuableWeight 0.25`, and `xrayWeight<Class>` for each class.
* **Clicks**
  * `clickWindow 100`, `clickBurstGapTicks 8`, `clickMinCps 7`.
  * `clickConstSd 0.3`, `clickLockBand 1.25`, `clickDispersionMax 1.25`.
  * `clickEvenMinPlayers 30`, `clickEvenNullRate 0.35`, `clickEvenMinWindows 30`, `clickEvenMinHits 20`.
  * `clickNullRate 0.25`, `clickMinWindows 8`, `clickMinHits 6`.
* **Aim**
  * Grid: `aimGridSamples 256`, `aimGridCoherence 0.9`, `aimGridTolerance 0.1`.
  * Off-grid baseline: `aimSegmentTicks 10`, `aimMinBaselineSegments 50`, `aimOffGridFloor 0.10`,
    `aimZeroPitchFloor 0.25`.
  * Lock: `aimLockWindow 40`, `aimLockMinTargetSpeed 1.0`, `aimLockErrorFraction 0.08`,
    `aimLockAbsoluteDeg 0.6`, `aimLockNullRate 0.15`.
  * Snap: `aimSnapFromDeg 15`, `aimSnapLandDeg 0.35`, `aimSnapMinRotation 10`, `aimSnapNullRate 0.10`.
  * Flick: `aimFlickMinDeg 10`, `aimFlickReturnTolerance 0.15`, `aimFlickNullRate 0.05`.
  * Attack rotation: `aimAttackRotWindow 60`, `aimAttackRotNullRate 0.10`.
  * Switch: `aimSwitchMinSeparation 40`, `aimSwitchMaxTicks 2`, `aimSwitchNullRate 0.20`.
  * `aimMinHits 8`.
* **Fish**
  * `fishFastMs 80`, `fishFastNullRate 0.25`.
  * `fishWindow 12`, `fishConstSdMs 15`, `fishConstNullRate 0.08`.
  * `fishRecastSdMs 30`, `fishRecastNullRate 0.10`.
  * `fishMaxReactionMs 2000`, `fishMaxRecastMs 5000`, `fishMinCatches 30`, `fishMinHits 6`.
  * `fishTurnStillTicks 20`, `fishTurnGapTicks 3`, `fishTurnMinDeg 3.0`, `fishTurnAfterReelTicks 100`,
    `fishTurnNullRate 0.12`, `fishTurnMinTrials 8`, `fishTurnMinHits 7`.
* **Bot**
  * Centre: `botCenterDeg 0.5`, `botCenterNullRate 0.08`, `botMinDigs 60`, `botMinHits 15`.
  * Yaw jitter: `botJitterWindowTicks 100`, `botJitterMinYawTicks 40`, `botJitterMaxDeg 2.5`,
    `botJitterMinFlipShare 0.4`, `botJitterBusyShare 0.85`, `botJitterBusyFlipShare 0.3`, `botJitterNullRate 0.01`, `botJitterMinWindows 20`, `botJitterMinHits 10`.
  * Auto-walk: `botWalkWindowTicks 200`, `botWalkMinYawTicks 6`, `botWalkMinYawDeg 20`, `botWalkNullRate 0.03`,
    `botWalkMinWindows 30`, `botWalkMinHits 12`.
  * Target lock: `botLockPitchDeg 0.1`, `botLockYawDeg 1.25`, `botLockNullRate 0.03`, `botLockMinDigs 40`,
    `botLockMinHits 12`.
  * Snap: `botSnapMinDeg 15`, `botSnapNullRate 0.08`, `botSnapMinTrials 40`, `botSnapMinHits 15`.
  * Repeated rotation: `botRepeatMinActiveTicks 48`, `botRepeatNullRate 0.002`, `botRepeatMinWindows 6`,
    `botRepeatMinHits 4`.
  * Repeated input: `botInputMinTicks 160`, `botInputMinRunTicks 6`, `botInputNullRate 0.003`,
    `botInputMinTrials 10`, `botInputMinHits 5`.
  * Combined: `botEpochTicks 1200`, `botEpochMinSigns 3`, `botEpochTimingShare 0.7`, `botEpochCenterDeg 1.5`,
    `botCombinedNullRate 0.01`, `botCombinedMinEpochs 15`, `botCombinedMinHits 8`.
* **Edge**: `edgeNullRate 0.70`, `edgeMinGroundTicks 3`, `edgeMinSpeed 0.15`, `edgeMinJumps 30`,
  `edgeMinHits 20`.
* **Freecam**: `freecamAngleDeg 20`, `freecamOffAngleDeg 60`, `freecamNullRate 0.08`,
  `freecamThinMillis 2000`, `freecamMinInteractions 30`, `freecamMinHits 10`.

**Tuning rule**: only *raise* null rates or *lower* `flagP` on a live server until you have labelled data.
Check `pc.report()` / `explain(detector)` for flagged and cleared players.

## 7. Known limitations / TODO

* Null rates and thresholds are calibrated against simulations in the tests, not against real player
  data. Collect `report()` output from staff-verified players before lowering anything.
* Container and spawner weights default to 0. Structure-finding ESP needs a separate test, because
  structures are not horizontally stationary.
* Zero-pitch tracking, constant angular velocity, acceleration kurtosis and path repetition are supporting
  features only.
* No Bukkit or Velocity integration is included. Line of sight, target selection, walk-off prediction and
  the BlockProbe adapter are platform work.
* `StatMath.fisher` underflows to 0 for χ²/2 > ~745. Cortex uses its own log-space Fisher
  (`CortexStats.fisherP`).
