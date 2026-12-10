/**
 * Server-side prediction of client-simulated vehicles, ported 1:1 from the vanilla 26.2 client.
 *
 * <h2>Which vehicles the client simulates</h2>
 * A vehicle is simulated by the client exactly when {@code isLocalInstanceAuthoritative()} holds,
 * i.e. its {@code getControllingPassenger()} is the local player. The client then sends
 * {@code ServerboundMoveVehiclePacket} after every tick and the server accepts the position. Per
 * {@link dev.relaxedac.bukkit.engine.vehicle.VehicleKind#isClientAuthoritative}:
 * <ul>
 * <li><b>boats and rafts</b> (all wood types, chest variants, bamboo rafts): the player is the first
 *     passenger;</li>
 * <li><b>AbstractHorse</b> (horse, donkey, mule, skeleton horse, zombie horse, llama, trader llama,
 *     camel, camel husk): saddled and the player is the first passenger. Llamas only qualify with a
 *     command-given saddle-slot item;</li>
 * <li><b>pig</b> / <b>strider</b>: saddled, the player is first and holds a carrot / warped fungus on a
 *     stick in either hand;</li>
 * <li><b>happy ghast</b>: wearing a harness, not on still-timeout (synced STAYS_STILL), player first;</li>
 * <li><b>nautilus</b> / <b>zombie nautilus</b>: saddled, player first;</li>
 * <li><b>minecarts</b>: never. {@code AbstractMinecart} has no controlling passenger, so minecarts are
 *     server-authoritative; the server only reads {@code ServerPlayer.getLastClientMoveIntent()}.</li>
 * </ul>
 * Mobs that a player merely sits on (ravager, etc.) only accept mob controllers.
 *
 * <h2>Design</h2>
 * <ul>
 * <li>{@link dev.relaxedac.bukkit.engine.vehicle.VehicleKind}: entity type, mapped from a registry name
 *     ({@code "minecraft:oak_boat"}). It also holds per-type constants: dimensions (baby sizes and SCALE
 *     included), default attributes, water slow-down, rearing and the can_float_while_ridden tag.</li>
 * <li>{@link dev.relaxedac.bukkit.engine.vehicle.VehicleBody}: persistent, cloneable per-entity state
 *     (position, motion, collision flags, fluid state, boat status, jump/dash/boost/pose state).</li>
 * <li>{@link dev.relaxedac.bukkit.engine.vehicle.VehicleEnv}: server-known attributes, effects,
 *     equipment and flags.</li>
 * <li>{@link dev.relaxedac.bukkit.engine.vehicle.VehicleInput}: packet-derived input for one tick (keys,
 *     controller rotation, riding jump, sprint) plus clientbound events the client processed before the
 *     tick. Its javadoc documents which packet maps to which tick.</li>
 * <li>{@link dev.relaxedac.bukkit.engine.vehicle.VehicleSimulator}: {@code tick(body, input, env, world)}
 *     runs one client tick in vanilla call order, then exposes uncertainty flags for the caller.</li>
 * </ul>
 *
 * <h2>Step height</h2>
 * Boats use {@code Entity.maxUpStep() == 0}. Living mounts use {@code LivingEntity.maxUpStep()}, which
 * is {@code max(STEP_HEIGHT, 1.0F)} while a player controls them: horses 1.0, camels 1.5, all others at
 * least 1.0.
 *
 * <h2>Tick structure</h2>
 * Boats: {@code getStatus -> Entity.baseTick (fluid push) -> floatBoat -> controlBoat -> move ->
 * applyEffectsFromBlocks x2}. Living mounts: {@code [strider suffocation] -> Entity.baseTick ->
 * aiStep (small-motion cut-off per axis) -> travelRidden (getRiddenInput -> tickRidden ->
 * getRiddenSpeed -> travel) -> applyEffectsFromBlocks -> class tick tails (rearing counter, dash
 * cooldowns, camel stand-up in water, floatStrider)}.
 *
 * <h2>Approximations and caller responsibilities</h2>
 * <ul>
 * <li>The fall-distance reset ray cast in {@code Entity.move} (movement of 1 block or more with nonzero
 *     fall distance) is evaluated as a ray against full cubes and water boxes, not with vanilla's DDA
 *     traversal.</li>
 * <li>Geyser launches run after the vehicle tick on the client: call
 *     {@link dev.relaxedac.bukkit.engine.vehicle.VehicleSimulator#applyGeyser} between ticks.</li>
 * <li>Server motion packets (knockback, boat bubble-column launch/drag), metadata (horse standing,
 *     camel dash and pose, boost time) and teleports must be placed by the caller via
 *     {@link dev.relaxedac.bukkit.engine.vehicle.VehicleInput} event fields or by editing the body.</li>
 * <li>Entity colliders (boats, shulkers, other vehicles; boats also collide with pushable entities)
 *     come from the {@link dev.relaxedac.bukkit.engine.physics.CollisionWorld}'s entity boxes.</li>
 * </ul>
 */
package dev.relaxedac.bukkit.engine.vehicle;
