package me.fix.susac;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Prevention: turns detections into protection so cheats do not just get reported, they stop working.
 *
 *  - Movement cheats are SET BACK to the player's last legitimate ground position (see MoveChecks).
 *  - Impossible actions are CANCELLED as they happen: hits from too far / not looking at the target / with a
 *    container open, block breaks and placements that are too fast or out of reach, item use and inventory
 *    clicks faster than a human can.
 *  - After a serious combat flag (silent aim, multi-aura, crystal aura...) the player is locked out of dealing
 *    damage for a few seconds.
 *
 * Everything can be switched off per check in config.yml (prevention.checks.*), globally with /sus prevent off,
 * or tried in "dry-run" mode that only logs what it would have done.
 */
final class Prevention implements Listener {

    /** Flags that lock a player out of dealing damage for prevention.combat-lockout-seconds. */
    private static final Set<String> LOCKOUT = Set.of("SilentAim", "MultiAura", "CrystalAura", "NoSwing", "InvAction");

    private final SusAC plugin;
    private final Core core;
    private final Map<UUID, Long> lockoutUntil = new HashMap<>();
    private final Map<UUID, ArrayDeque<Long>> hitTimes = new HashMap<>();
    private final Map<String, Long> dryLog = new HashMap<>();

    long setbacks = 0;
    long cancels = 0;
    long lockouts = 0;

    Prevention(SusAC plugin, Core core) {
        this.plugin = plugin;
        this.core = core;
    }

    // ---------- switches ----------
    boolean enabled() {
        return plugin.getConfig().getBoolean("prevention.enabled", true);
    }

    boolean dry() {
        return plugin.getConfig().getBoolean("prevention.dry-run", false);
    }

    /** Is prevention switched on for this particular check? (default: yes, if the key is missing) */
    boolean on(String check) {
        return enabled() && plugin.getConfig().getBoolean("prevention.checks." + check.toLowerCase(Locale.ROOT), true);
    }

    private double num(String path, double def) {
        return plugin.getConfig().getDouble(path, def);
    }

    private void dryNote(Player p, String check, String what) {
        long now = System.currentTimeMillis();
        String key = p.getUniqueId() + check;
        Long last = dryLog.get(key);
        if (last != null && now - last < 5000) return;
        dryLog.put(key, now);
        plugin.getLogger().info("[prevention dry-run] would " + what + " for " + p.getName() + " (" + check + ")");
    }

    // ---------- actions ----------
    /** Cancels the event. Returns true only if it really was cancelled (not in dry-run, not when switched off). */
    boolean cancel(Player p, String check, Cancellable e, String why) {
        if (!on(check)) return false;
        if (dry()) {
            dryNote(p, check, "cancel (" + why + ")");
            return false;
        }
        e.setCancelled(true);
        cancels++;
        return true;
    }

    /** Teleports the player back to a position they legitimately stood on. */
    void setback(Player p, Location dest, String check) {
        if (!on(check) || dest == null) return;
        if (dry()) {
            dryNote(p, check, "set back");
            return;
        }
        if (dest.getWorld() == null || dest.getWorld() != p.getWorld()) return;
        if (!dest.getBlock().isPassable() || !dest.clone().add(0, 1, 0).getBlock().isPassable()) return;
        final Location to = dest.clone();
        to.setYaw(p.getLocation().getYaw());
        to.setPitch(p.getLocation().getPitch());
        core.selfTeleport(p);
        setbacks++;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!p.isOnline() || p.isDead()) return;
            p.teleport(to, PlayerTeleportEvent.TeleportCause.PLUGIN);
            p.setVelocity(new Vector(0, 0, 0));
            p.setFallDistance(0f);
            core.clearSelfTeleport(p); // in case another plugin cancelled the teleport
        });
    }

    /** Called for every flag. Serious combat flags lock the player out of dealing damage for a moment. */
    void onFlag(Player p, String check) {
        if (!LOCKOUT.contains(check)) return;
        if (!on("lockout") || dry()) return;
        long secs = (long) num("prevention.combat-lockout-seconds", 3);
        if (secs <= 0) return;
        lockoutUntil.put(p.getUniqueId(), System.currentTimeMillis() + secs * 1000L);
        lockouts++;
    }

    /** Blacklisted client brand: optionally refuse to let them play. */
    void brand(Player p, String brand) {
        if (!enabled() || !plugin.getConfig().getBoolean("prevention.kick-blacklisted-brand", false)) return;
        if (dry()) {
            dryNote(p, "clientbrand", "kick (client brand '" + brand + "')");
            return;
        }
        String msg = plugin.getConfig().getString("prevention.brand-kick-message", "&cThis client is not allowed on the server.");
        p.kick(SusAC.color(msg));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        lockoutUntil.remove(id);
        hitTimes.remove(id);
    }

    // ---------- combat: stop the hit itself ----------
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p) || core.exempt(p) || !enabled()) return;
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK) return;
        Entity t = e.getEntity();
        long now = System.currentTimeMillis();

        // 1) lockout after a serious combat flag
        Long until = lockoutUntil.get(p.getUniqueId());
        if (until != null && now < until) {
            cancel(p, "lockout", e, "combat lockout");
            return;
        }

        // 2) attacking with a chest / menu open is impossible for a real client
        InventoryType it = p.getOpenInventory().getType();
        if (it != InventoryType.CRAFTING && it != InventoryType.CREATIVE) {
            if (cancel(p, "invaction", e, "container open")) return;
        }

        // 3) more hits per second than a human can click
        ArrayDeque<Long> q = hitTimes.computeIfAbsent(p.getUniqueId(), k -> new ArrayDeque<>());
        q.addLast(now);
        while (!q.isEmpty() && now - q.peekFirst() > 1000) q.pollFirst();
        if (q.size() > (int) num("prevention.max-hits-per-second", 20)) {
            if (cancel(p, "maxhits", e, q.size() + " hits/sec")) return;
        }

        // 4) clearly out of reach (lag compensated)
        double dist = core.minReach(p, t);
        if (dist > num("prevention.reach-cancel", 3.6)) {
            if (cancel(p, "reach", e, String.format("%.2f blocks", dist))) return;
        }

        // 5) the crosshair was nowhere near the target (generous margin, so only blatant misses are stopped)
        if (t instanceof LivingEntity && !core.inGrace(p)
                && !core.lookingAt(p, t, num("prevention.hitray-margin", 1.0))) {
            cancel(p, "hitray", e, "not looking at target");
        }
    }
}
