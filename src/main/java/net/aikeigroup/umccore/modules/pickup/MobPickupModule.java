package net.aikeigroup.umccore.modules.pickup;

import io.papermc.paper.entity.TeleportFlag;
import net.aikeigroup.umccore.core.AbstractModule;
import net.aikeigroup.umccore.util.Text;
import org.bukkit.Location;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDismountEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.player.PlayerToggleSneakEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets players pick up a mob or boat and carry it on their head, then drop or
 * throw it. Carried entities follow the player across teleports when enabled.
 *
 * <p>Interaction: right-click a mob or boat (empty hand by default) to lift it
 * onto the player's head; tap sneak to drop it or hold sneak to throw it. Gated
 * by permission and configurable rules (mob categories, boats, blacklist,
 * require sneak, hold item).</p>
 *
 * <p>Toggle with {@code modules.pickup} in config.yml.</p>
 */
public final class MobPickupModule extends AbstractModule {

    private boolean requireSneak;
    private boolean allowHostile;
    private boolean allowPassive;
    private boolean allowBoats;
    private boolean carryOnTeleport;
    private boolean carryOnCrossWorldTeleport;
    private boolean requireEmptyHand;
    private boolean perMobPermission;
    private double maxHealth;
    private List<String> blacklist;

    // Throw-on-hold-sneak with an oscillating charge meter.
    private boolean throwEnabled;
    private int tapMaxMs;         // release under this = drop, not throw
    private double throwMinPower;
    private double throwMaxPower;
    private int chargeCycleTicks;  // ticks for one full->min->full oscillation

    /** Active charge sessions (player holding sneak while carrying an entity). */
    private final Map<UUID, ChargeSession> charging = new ConcurrentHashMap<>();

    /** Entities temporarily detached during a player teleport. */
    private final Map<UUID, List<Entity>> pendingTeleports = new ConcurrentHashMap<>();

    /** Boats carried above a player's head (boats do not render reliably as player passengers). */
    private final Map<UUID, Boat> carriedBoats = new ConcurrentHashMap<>();

    /** Mobs currently carried by a player (used to recover if a teleport command ejects passengers before PlayerTeleportEvent). */
    private final Map<UUID, Entity> carriedMobs = new ConcurrentHashMap<>();

    /** Mobs unexpectedly dismounted just before a teleport (e.g. /tp, /tpa, /home). */
    private final Map<UUID, DismountedCarry> recentlyDismounted = new ConcurrentHashMap<>();

    private record DismountedCarry(Entity entity, long atMs) {}

    private static final long TELEPORT_RECOVER_WINDOW_MS = 3000L;

    /** Per-player charge state while holding sneak. */
    private static final class ChargeSession {
        final long startMs;
        int ticks;
        double lastFraction; // 0..1 charge at the latest tick
        ChargeSession(long startMs) {
            this.startMs = startMs;
        }
    }

    public MobPickupModule() {
        super("pickup");
    }

    @Override
    protected String configName() {
        return "pickup";
    }

    @Override
    protected void enable() {
        // Default false: sneak is reserved for the drop/throw control, so
        // pickup is a plain right-click.
        requireSneak = config().getBoolean("require-sneak", false);
        allowHostile = config().getBoolean("allow-hostile", true);
        allowPassive = config().getBoolean("allow-passive", true);
        allowBoats = config().getBoolean("allow-boats", true);
        carryOnTeleport = config().getBoolean("carry-on-teleport", true);
        carryOnCrossWorldTeleport = config().getBoolean("carry-on-cross-world-teleport", false);
        requireEmptyHand = config().getBoolean("require-empty-hand", true);
        perMobPermission = config().getBoolean("per-mob-permission", false);
        maxHealth = config().getDouble("max-health", 0); // 0 = no limit
        blacklist = config().getStringList("blacklist-types").stream()
                .map(s -> s.toLowerCase(Locale.ROOT)).toList();

        throwEnabled = config().getBoolean("throw.enabled", true);
        tapMaxMs = Math.max(0, config().getInt("throw.tap-max-ms", 200));
        throwMinPower = config().getDouble("throw.min-power", 0.6);
        throwMaxPower = config().getDouble("throw.max-power", 2.4);
        chargeCycleTicks = Math.max(10, config().getInt("throw.charge-cycle-ticks", 30));

        listen(new PickupListener());
        // Per-tick boat carry positioning and throw-charge meter animation.
        track(scheduler.runTimer(this::tick, 1L, 1L));
    }

    @Override
    protected void disable() {
        charging.clear();
        pendingTeleports.clear();
        carriedMobs.clear();
        recentlyDismounted.clear();
        for (Boat boat : carriedBoats.values()) {
            if (boat.isValid()) {
                boat.setGravity(true);
            }
        }
        carriedBoats.clear();
    }

    private final class PickupListener implements Listener {

        @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
        public void onInteract(PlayerInteractEntityEvent event) {
            if (event.getHand() != EquipmentSlot.HAND) {
                return;
            }
            Player player = event.getPlayer();
            if (requireSneak && !player.isSneaking()) {
                return;
            }
            if (requireEmptyHand
                    && !player.getInventory().getItemInMainHand().getType().isAir()) {
                return;
            }
            Entity target = event.getRightClicked();
            if (!isCarryable(target)) {
                return;
            }

            // If already carrying something, drop it instead of picking a new one.
            if (isCarrying(player)) {
                event.setCancelled(true);
                dropCarried(player);
                return;
            }

            if (target instanceof Boat) {
                if (!player.hasPermission("umccore.pickup.boat")) {
                    feedback(player, "pickup.no-boat-perm");
                    return;
                }
            } else if (!player.hasPermission("umccore.pickup.use")) {
                return;
            }

            if (!canPickup(player, target)) {
                return;
            }

            event.setCancelled(true);
            pickUp(player, target);
        }

        // Sneak controls drop/throw while carrying a mob:
        //   - quick tap sneak (< tap-max-ms)  -> drop the mob in front
        //   - hold sneak                       -> a power meter oscillates
        //     (full -> min -> full ...) on the action bar; release to throw the
        //     mob with the power shown at that instant.
        @EventHandler
        public void onToggleSneak(PlayerToggleSneakEvent event) {
            Player player = event.getPlayer();
            if (!isCarrying(player)) {
                charging.remove(player.getUniqueId());
                return;
            }
            if (event.isSneaking()) {
                if (!throwEnabled) {
                    dropCarried(player);
                    return;
                }
                // Begin charging (the per-tick task animates the meter).
                charging.put(player.getUniqueId(), new ChargeSession(System.currentTimeMillis()));
            } else {
                ChargeSession session = charging.remove(player.getUniqueId());
                if (session == null) {
                    // Already sneaking at pickup time — ignore this release.
                    return;
                }
                long held = System.currentTimeMillis() - session.startMs;
                if (!throwEnabled || held < tapMaxMs) {
                    dropCarried(player);
                } else {
                    throwCarried(player, session.lastFraction);
                }
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onTeleport(PlayerTeleportEvent event) {
            Location to = event.getTo();
            if (to == null || event.getCause() == PlayerTeleportEvent.TeleportCause.SPECTATE) {
                return;
            }
            Player player = event.getPlayer();
            UUID playerId = player.getUniqueId();
            boolean crossWorld = to.getWorld() != null
                    && !to.getWorld().equals(event.getFrom().getWorld());
            if (!carryOnTeleport || (crossWorld && !carryOnCrossWorldTeleport)) {
                charging.remove(playerId);
                pendingTeleports.remove(playerId);
                DismountedCarry dismounted = recentlyDismounted.remove(playerId);
                boolean hadCarried = isCarrying(player) || (dismounted != null
                        && System.currentTimeMillis() - dismounted.atMs() <= TELEPORT_RECOVER_WINDOW_MS);
                dropCarried(player);
                if (hadCarried && crossWorld && !carryOnCrossWorldTeleport) {
                    feedback(player, "pickup.cross-world-dropped");
                }
                return;
            }
            List<Entity> carried = new ArrayList<>();
            for (Entity passenger : new ArrayList<>(player.getPassengers())) {
                if (isCarryable(passenger)) {
                    carriedMobs.remove(playerId, passenger);
                    player.removePassenger(passenger);
                    passenger.teleport(to);
                    carried.add(passenger);
                }
            }
            DismountedCarry dismounted = recentlyDismounted.remove(playerId);
            if (dismounted != null
                    && System.currentTimeMillis() - dismounted.atMs() <= TELEPORT_RECOVER_WINDOW_MS
                    && dismounted.entity().isValid() && !dismounted.entity().isDead()
                    && !carried.contains(dismounted.entity())) {
                dismounted.entity().teleport(to);
                carried.add(dismounted.entity());
            }
            Boat boat = carriedBoats.get(playerId);
            if (boat != null && boat.isValid() && !boat.isDead()) {
                teleportBoat(boat, to);
                carried.add(boat);
            }
            if (carried.isEmpty()) {
                return;
            }

            charging.remove(playerId);
            boolean alreadyPending = pendingTeleports.containsKey(playerId);
            List<Entity> pending = pendingTeleports.computeIfAbsent(playerId, k -> new ArrayList<>());
            for (Entity entity : carried) {
                if (!pending.contains(entity)) {
                    pending.add(entity);
                }
            }

            if (!alreadyPending) {
                runLaterTracked(() -> reattachAfterTeleport(playerId), 5L);
            }
        }

        @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
        public void onVehicleEnter(VehicleEnterEvent event) {
            if (event.getVehicle() instanceof Boat boat && isBoatCarried(boat)) {
                event.setCancelled(true);
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        public void onVehicleDestroy(VehicleDestroyEvent event) {
            if (event.getVehicle() instanceof Boat boat) {
                carriedBoats.entrySet().removeIf(e -> e.getValue().getUniqueId().equals(boat.getUniqueId()));
            }
        }

        @EventHandler
        public void onDismount(EntityDismountEvent event) {
            if (event.getDismounted() instanceof Player player && isCarryable(event.getEntity())) {
                UUID playerId = player.getUniqueId();
                charging.remove(playerId);
                Entity entity = event.getEntity();
                if (carriedMobs.remove(playerId, entity) && carryOnTeleport
                        && entity.isValid() && !entity.isDead()) {
                    recentlyDismounted.put(playerId, new DismountedCarry(entity, System.currentTimeMillis()));
                }
            }
        }

        @EventHandler
        public void onQuit(PlayerQuitEvent event) {
            // Drop anything carried so it isn't lost when the player leaves.
            UUID playerId = event.getPlayer().getUniqueId();
            charging.remove(playerId);
            pendingTeleports.remove(playerId);
            carriedMobs.remove(playerId);
            recentlyDismounted.remove(playerId);
            dropCarried(event.getPlayer());
        }
    }

    private void tick() {
        carryTick();
        chargeTick();
    }

    /**
     * Keeps carried boats hovering above the carrier's head with gravity off.
     */
    private void carryTick() {
        if (carriedBoats.isEmpty()) {
            return;
        }
        for (var entry : carriedBoats.entrySet()) {
            UUID playerId = entry.getKey();
            Boat boat = entry.getValue();
            Player player = plugin.getServer().getPlayer(playerId);
            if (player == null || !player.isOnline() || player.isDead()
                    || !boat.isValid() || boat.isDead()) {
                carriedBoats.remove(playerId);
                charging.remove(playerId);
                if (boat.isValid()) {
                    boat.setGravity(true);
                }
                continue;
            }
            if (pendingTeleports.containsKey(playerId)) {
                continue;
            }
            boat.setGravity(false);
            boat.setVelocity(new Vector(0, 0, 0));
            teleportBoat(boat, boatHeadLocation(player));
        }
    }

    /**
     * Per-tick charge animation: for each player holding sneak while carrying a
     * mob, advance an oscillating power fraction and render it as a bar on the
     * action bar so they can time a throw.
     */
    private void chargeTick() {
        if (charging.isEmpty()) {
            return;
        }
        for (var entry : charging.entrySet()) {
            Player player = plugin.getServer().getPlayer(entry.getKey());
            ChargeSession session = entry.getValue();
            if (player == null || !isCarrying(player)) {
                charging.remove(entry.getKey());
                continue;
            }
            session.ticks++;
            // Triangle wave 0..1..0 over chargeCycleTicks: full -> min -> full.
            double phase = (session.ticks % chargeCycleTicks) / (double) chargeCycleTicks;
            double fraction = 1.0 - Math.abs(1.0 - 2.0 * phase); // 0..1..0
            session.lastFraction = fraction;
            player.sendActionBar(renderChargeBar(fraction));
        }
    }

    /** Builds an eye-catching MiniMessage power bar for the given 0..1 charge. */
    private net.kyori.adventure.text.Component renderChargeBar(double fraction) {
        int total = 20;
        int filled = (int) Math.round(fraction * total);
        String tmpl = plugin.configs().messages().getString("pickup.charge",
                "<gray>Throw power</gray> <white>[</white>{bar}<white>]</white> <yellow>{percent}%</yellow>");
        // Colour shifts green -> yellow -> red as power rises, for quick reading.
        String color = fraction < 0.4 ? "#57f287" : fraction < 0.75 ? "#faa61a" : "#ff4d4d";
        StringBuilder bar = new StringBuilder();
        bar.append("<").append(color).append(">");
        bar.append("|".repeat(Math.max(0, filled)));
        bar.append("<dark_gray>");
        bar.append("|".repeat(Math.max(0, total - filled)));
        String out = tmpl
                .replace("{bar}", bar.toString())
                .replace("{percent}", String.valueOf((int) Math.round(fraction * 100)));
        return Text.mm(out);
    }

    private void reattachAfterTeleport(UUID playerId) {
        List<Entity> entities = pendingTeleports.remove(playerId);
        if (entities == null || entities.isEmpty()) {
            return;
        }
        Player player = plugin.getServer().getPlayer(playerId);
        if (player == null || !player.isOnline() || player.isDead()) {
            return;
        }
        Location destination = player.getLocation();
        for (Entity entity : entities) {
            if (entity == null || !entity.isValid() || entity.isDead()) {
                continue;
            }
            if (entity instanceof Boat boat) {
                teleportBoat(boat, boatHeadLocation(player));
                continue;
            }
            boolean sameWorld = entity.getWorld().equals(destination.getWorld());
            if (!sameWorld || entity.getLocation().distanceSquared(destination) > 1.0) {
                if (!entity.teleport(destination)) {
                    continue;
                }
            }
            if (!entity.isInsideVehicle() && entity.getPassengers().isEmpty()) {
                if (player.addPassenger(entity)) {
                    carriedMobs.put(playerId, entity);
                }
            }
        }
    }

    // --- Pickup / drop logic ----------------------------------------------

    private static Location boatHeadLocation(Player player) {
        Location loc = player.getLocation();
        double upwardLead = Math.max(0.0, player.getVelocity().getY());
        loc.add(0, player.getHeight() + 0.70 + upwardLead, 0);
        loc.setPitch(0f);
        return loc;
    }

    private static boolean teleportBoat(Boat boat, Location target) {
        if (boat.getPassengers().isEmpty()) {
            return boat.teleport(target);
        }
        if (boat.getWorld().equals(target.getWorld())) {
            return boat.teleport(target, TeleportFlag.EntityState.RETAIN_PASSENGERS);
        }
        // Cross-world: detach passengers, teleport boat and passengers, then re-seat.
        List<Entity> passengers = new ArrayList<>(boat.getPassengers());
        for (Entity p : passengers) {
            boat.removePassenger(p);
        }
        if (!boat.teleport(target)) {
            for (Entity p : passengers) {
                if (p.isValid() && !p.isDead()) {
                    boat.addPassenger(p);
                }
            }
            return false;
        }
        for (Entity p : passengers) {
            if (p.isValid() && !p.isDead() && p.teleport(target)) {
                boat.addPassenger(p);
            }
        }
        return true;
    }

    private void pickUp(Player player, Entity entity) {
        if (entity instanceof Boat boat) {
            boat.setGravity(false);
            boat.setVelocity(new Vector(0, 0, 0));
            if (teleportBoat(boat, boatHeadLocation(player))) {
                carriedBoats.put(player.getUniqueId(), boat);
                feedback(player, "pickup.picked");
            } else {
                boat.setGravity(true);
            }
            return;
        }
        // Mobs ride the player's head as a native passenger.
        boolean ok = player.addPassenger(entity);
        if (ok) {
            carriedMobs.put(player.getUniqueId(), entity);
            recentlyDismounted.remove(player.getUniqueId());
            feedback(player, "pickup.picked");
        }
    }

    private void releaseEntity(Player player, Entity entity, double throwPower) {
        Location target = player.getEyeLocation().add(player.getLocation().getDirection());
        if (entity instanceof Boat boat) {
            boat.setGravity(true);
            teleportBoat(boat, target);
        } else {
            carriedMobs.remove(player.getUniqueId(), entity);
            recentlyDismounted.remove(player.getUniqueId());
            player.removePassenger(entity);
            entity.teleport(target);
        }
        if (throwPower > 0) {
            Vector velocity = player.getLocation().getDirection().normalize()
                    .multiply(throwPower).add(new Vector(0, 0.35, 0));
            entity.setVelocity(velocity);
        } else {
            entity.setVelocity(new Vector(0, 0, 0));
        }
    }

    /**
     * Drops the carried mob or boat gently in front of the player (no launch).
     */
    public void dropCarried(Player player) {
        boolean dropped = false;
        for (Entity passenger : new ArrayList<>(player.getPassengers())) {
            if (isCarryable(passenger)) {
                releaseEntity(player, passenger, 0);
                dropped = true;
            }
        }
        Boat boat = carriedBoats.remove(player.getUniqueId());
        if (boat != null && boat.isValid()) {
            releaseEntity(player, boat, 0);
            dropped = true;
        }
        if (dropped) {
            feedback(player, "pickup.dropped");
        }
    }

    /**
     * Throws the carried mob or boat forward with power scaled by {@code fraction}
     * (0..1) — the value the charge meter showed when the player released sneak.
     */
    public void throwCarried(Player player, double fraction) {
        double power = throwMinPower + (throwMaxPower - throwMinPower) * clamp01(fraction);
        boolean thrown = false;
        for (Entity passenger : new ArrayList<>(player.getPassengers())) {
            if (isCarryable(passenger)) {
                releaseEntity(player, passenger, power);
                thrown = true;
            }
        }
        Boat boat = carriedBoats.remove(player.getUniqueId());
        if (boat != null && boat.isValid()) {
            releaseEntity(player, boat, power);
            thrown = true;
        }
        if (thrown) {
            player.getWorld().playSound(player.getLocation(),
                    org.bukkit.Sound.ENTITY_SNOWBALL_THROW, 1f, 1f);
            feedback(player, "pickup.thrown");
        }
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private boolean isCarryable(Entity entity) {
        return entity instanceof Mob || (allowBoats && entity instanceof Boat);
    }

    private boolean isBoatCarried(Boat boat) {
        UUID id = boat.getUniqueId();
        return carriedBoats.values().stream().anyMatch(b -> b.getUniqueId().equals(id));
    }

    private boolean isCarrying(Player player) {
        if (player.getPassengers().stream().anyMatch(this::isCarryable)) {
            return true;
        }
        Boat boat = carriedBoats.get(player.getUniqueId());
        if (boat != null) {
            if (boat.isValid() && !boat.isDead()) {
                return true;
            }
            carriedBoats.remove(player.getUniqueId());
        }
        return false;
    }

    private boolean canPickup(Player player, Entity entity) {
        String type = entity.getType().name().toLowerCase(Locale.ROOT);
        if (blacklist.contains(type)) {
            return false;
        }
        if (entity instanceof Boat boat) {
            if (!allowBoats) {
                feedback(player, "pickup.not-allowed");
                return false;
            }
            if (!player.hasPermission("umccore.pickup.boat")) {
                feedback(player, "pickup.no-boat-perm");
                return false;
            }
            boolean hasPlayerPassenger = boat.getPassengers().stream().anyMatch(p -> p instanceof Player);
            return !isBoatCarried(boat) && !boat.isInsideVehicle() && !hasPlayerPassenger;
        }
        if (!(entity instanceof Mob mob)) {
            return false;
        }
        boolean hostile = isHostile(mob);
        if (hostile && !allowHostile) {
            feedback(player, "pickup.not-allowed");
            return false;
        }
        if (!hostile && !allowPassive) {
            feedback(player, "pickup.not-allowed");
            return false;
        }
        if (hostile && !player.hasPermission("umccore.pickup.hostile")) {
            feedback(player, "pickup.no-hostile-perm");
            return false;
        }
        // Optional per-mob permission: umccore.pickup.mob.<type> (e.g.
        // umccore.pickup.mob.cow). The wildcard umccore.pickup.mob.* grants all.
        if (perMobPermission && !player.hasPermission("umccore.pickup.mob." + type)) {
            feedback(player, "pickup.no-mob-perm");
            return false;
        }
        if (maxHealth > 0 && mob instanceof LivingEntity le
                && le.getHealth() > maxHealth) {
            return false;
        }
        // Never pick up something already ridden/carrying, or a boss.
        if (mob.isInsideVehicle() || !mob.getPassengers().isEmpty()) {
            return false;
        }
        return true;
    }

    private boolean isHostile(Mob mob) {
        return mob instanceof org.bukkit.entity.Enemy;
    }

    private void feedback(Player player, String key) {
        player.sendActionBar(Text.mm(plugin.configs().messages().getString(key, key)));
    }
}
