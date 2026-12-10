package dev.relaxedac.bukkit.check;

import dev.relaxedac.bukkit.check.combat.CombatChecks;
import dev.relaxedac.bukkit.check.movement.GroundSpoofCheck;
import dev.relaxedac.bukkit.check.movement.LenientMovementCheck;
import dev.relaxedac.bukkit.check.movement.SimulationCheck;
import dev.relaxedac.bukkit.check.movement.TimerCheck;
import dev.relaxedac.bukkit.check.player.BadPacketsCheck;
import dev.relaxedac.bukkit.check.player.InventoryCheck;
import dev.relaxedac.bukkit.check.vehicle.VehicleCheck;
import dev.relaxedac.bukkit.check.world.WorldChecks;
import dev.relaxedac.bukkit.data.RacPlayer;
import dev.relaxedac.bukkit.data.TickData;

import java.util.ArrayList;
import java.util.List;

/** Owns every check instance of one player. Confined to the player's Netty thread. */
public final class CheckManager {
    private final RacPlayer player;
    private final List<Check> all = new ArrayList<>();

    public final SimulationCheck simulation;
    public final GroundSpoofCheck groundSpoof;
    public final TimerCheck timer;
    public final LenientMovementCheck lenient;
    public final BadPacketsCheck badPackets;
    public final InventoryCheck inventory;
    public final WorldChecks world;
    public final CombatChecks combat;
    public final VehicleCheck vehicle;
    public final CortexCheck cortex;

    public CheckManager(RacPlayer p) {
        this.player = p;
        simulation = add(new SimulationCheck(p));
        groundSpoof = add(new GroundSpoofCheck(p));
        timer = add(new TimerCheck(p));
        lenient = add(new LenientMovementCheck(p));
        badPackets = add(new BadPacketsCheck(p));
        inventory = add(new InventoryCheck(p));
        vehicle = add(new VehicleCheck(p));
        cortex = add(new CortexCheck(p));
        world = new WorldChecks(p, this);
        combat = new CombatChecks(p, this);
    }

    public <T extends Check> T add(T c) {
        all.add(c);
        return c;
    }

    public List<Check> all() { return all; }

    public Check byName(String name) {
        for (Check c : all) if (c.name.equalsIgnoreCase(name)) return c;
        return null;
    }

    /** Called right before the tick's packets are handled (client handleKeybinds happens first). */
    public void beforeTick() {
        badPackets.beginTick();
        world.beforeTick();
        combat.beforeTick();
    }

    /** Called after movement of the tick was processed (rotation and position of the tick are known). */
    public void afterTick(TickData t) {
        simulation.afterTick();
        groundSpoof.afterTick();
        if (!player.strictMovement()) lenient.onTick(t);
        world.afterTick(t);
        combat.afterTick(t);
        inventory.afterTick(t);
        badPackets.afterTick(t);
        player.cortex().afterTick(t);
    }

    public void everySecond() {
        for (Check c : all) c.decay();
        combat.everySecond();
        world.everySecond();
        inventory.everySecond();
        player.cortex().everySecond();
    }

    public double totalVl() {
        double v = 0;
        for (Check c : all) v += c.vl;
        return v;
    }
}
