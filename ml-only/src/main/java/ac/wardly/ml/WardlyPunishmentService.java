package ac.wardly.ml;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public final class WardlyPunishmentService implements Listener {

    private final WardlyMlPlugin plugin;
    private final Set<UUID> banning = ConcurrentHashMap.newKeySet();
    private final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> notifyCooldowns = new ConcurrentHashMap<>();

    public WardlyPunishmentService(WardlyMlPlugin plugin) {
        this.plugin = plugin;
    }

    public boolean isBanning(UUID uuid) {
        return uuid != null && banning.contains(uuid);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        if (!cfg.isPunishmentsEnabled()) return;

        Player attacker = resolvePlayer(event.getDamager());
        Player victim = event.getEntity() instanceof Player p ? p : null;

        if ((attacker != null && banning.contains(attacker.getUniqueId()))
                || (victim != null && banning.contains(victim.getUniqueId()))) {
            event.setCancelled(true);
            return;
        }

        double reducePct = 0.0;
        double boostPct = 0.0;
        if (attacker != null) {
            int atkBuf = WardlyBufferManager.INSTANCE.getBuffer(attacker.getUniqueId());
            if (atkBuf > 0) {
                if (WardlyBufferManager.INSTANCE.shouldLagMitigate(atkBuf)
                        && ThreadLocalRandom.current().nextDouble() < cfg.getLagMitigationChance()) {
                    event.setCancelled(true);
                    attacker.playSound(attacker.getLocation(), "entity.item.break", 0.35f, 0.6f);
                    return;
                }
                reducePct = WardlyBufferManager.INSTANCE.getDamageReducePercent(atkBuf);
                if (reducePct > 0.0) event.setDamage(Math.max(0.1, event.getDamage() * (1.0 - reducePct / 100.0)));
                boostPct = WardlyBufferManager.INSTANCE.getDamageIncreasePercent(atkBuf);
                if (victim != null && (reducePct > 0.0 || boostPct > 0.0)) notifyOpponent(victim, reducePct, boostPct);
            }
        }
        if (victim != null && attacker != null) {
            int vicBuf = WardlyBufferManager.INSTANCE.getBuffer(victim.getUniqueId());
            if (vicBuf > 0) {
                double incPct = WardlyBufferManager.INSTANCE.getDamageIncreasePercent(vicBuf);
                if (incPct > 0.0) {
                    event.setDamage(event.getDamage() * (1.0 + incPct / 100.0));
                    notifyOpponent(attacker, WardlyBufferManager.INSTANCE.getDamageReducePercent(vicBuf), incPct);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (!frozen.contains(event.getPlayer().getUniqueId())) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to != null && (from.getX() != to.getX() || from.getZ() != to.getZ())) {
            Location locked = from.clone();
            locked.setYaw(to.getYaw());
            locked.setPitch(to.getPitch());
            event.setTo(locked);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        notifyCooldowns.remove(uuid);
        plugin.getCombatTracker().removePlayer(uuid);
        if (banning.remove(uuid)) {
            frozen.remove(uuid);
            executeBanCommand(event.getPlayer().getName());
        }
    }

    private void notifyOpponent(Player target, double reducePct, double boostPct) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        if (!cfg.isNotifyOpponentEnabled()) return;
        long now = System.currentTimeMillis();
        Long last = notifyCooldowns.get(target.getUniqueId());
        if (last != null && (now - last) < cfg.getNotifyOpponentCooldownMs()) return;
        notifyCooldowns.put(target.getUniqueId(), now);

        String tmpl = (reducePct > 0 && boostPct > 0) ? cfg.getNotifyOpponentBoostMsg()
                : (reducePct > 0 ? cfg.getNotifyOpponentMsg() : cfg.getNotifyOpponentOnlyBoostMsg());
        Component comp = WardlyCloudClient.mm(tmpl
                .replace("%reduce%", String.format(Locale.US, "%.0f", reducePct))
                .replace("%boost%", String.format(Locale.US, "%.0f", boostPct)));
        if ("chat".equals(cfg.getNotifyOpponentMode())) target.sendMessage(comp);
        else target.sendActionBar(comp);
    }

    public void triggerBan(UUID uuid, String playerName, String check) {
        triggerBan(uuid, playerName, check, WardlyConfig.INSTANCE.getBanAnimation(), false);
    }

    public void triggerBan(UUID uuid, String playerName, String check, String anim, boolean previewOnly) {
        if (!previewOnly && !banning.add(uuid)) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            Player p = Bukkit.getPlayer(uuid);
            if (p == null || !p.isOnline()) {
                if (!previewOnly) { banning.remove(uuid); executeBanCommand(playerName); }
                return;
            }
            if ("none".equalsIgnoreCase(anim)) {
                if (!previewOnly) finishBan(p, check);
                return;
            }
            frozen.add(uuid);
            World w = p.getWorld();
            Location base = p.getLocation();
            new BukkitRunnable() {
                int step = 0;
                @Override
                public void run() {
                    if (!p.isOnline()) { cancel(); return; }
                    if ("lightning".equalsIgnoreCase(anim)) {
                        if (step % 8 == 0) w.strikeLightningEffect(p.getLocation());
                        spawnSafe(w, PARTICLE_CRIT, p.getLocation().add(0, 1, 0), 18, 0.5, 0.8, 0.5, 0.1);
                    } else if ("levitate".equalsIgnoreCase(anim)) {
                        p.setVelocity(new Vector(0, 0.18, 0));
                        spawnSafe(w, PARTICLE_END_ROD, p.getLocation().add(0, 0.5, 0), 12, 0.4, 0.4, 0.4, 0.02);
                    } else {
                        // meteor
                        double h = Math.max(0.5, 12.0 - step * 0.45);
                        Location meteor = base.clone().add(0, h, 0);
                        spawnSafe(w, PARTICLE_FLAME, meteor, 25, 0.4, 0.4, 0.4, 0.04);
                        spawnSafe(w, PARTICLE_LAVA, meteor, 8, 0.3, 0.3, 0.3, 0.02);
                    }
                    step++;
                    if (step >= 26) {
                        cancel();
                        frozen.remove(uuid);
                        if (WardlyConfig.INSTANCE.isBanExplode()) {
                            spawnSafe(w, PARTICLE_EXPLOSION, p.getLocation().add(0, 1, 0), 2, 0.0, 0.0, 0.0, 0.0);
                            w.playSound(p.getLocation(), "entity.generic.explode", 1.0f, 0.85f);
                        }
                        if (!previewOnly) finishBan(p, check);
                    }
                }
            }.runTaskTimer(plugin, 0L, 2L);
        });
    }

    private void finishBan(Player p, String check) {
        UUID uuid = p.getUniqueId();
        String name = p.getName();
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        if (cfg.isBanDropItems()) {
            double r = cfg.getBanDropRadius();
            Location loc = p.getLocation().add(0, 0.8, 0);
            for (ItemStack item : p.getInventory().getContents()) {
                if (item == null || item.getType() == Material.AIR) continue;
                Item dropped = p.getWorld().dropItem(loc, item.clone());
                double angle = ThreadLocalRandom.current().nextDouble(Math.PI * 2);
                dropped.setVelocity(new Vector(Math.cos(angle) * r * 0.12, 0.35, Math.sin(angle) * r * 0.12));
            }
            p.getInventory().clear();
        }
        if (cfg.isBanBroadcast()) {
            Component bc = WardlyCloudClient.mm(cfg.getBanBroadcastMsg().replace("%player%", name).replace("%check%", check));
            Bukkit.broadcast(bc);
        }
        banning.remove(uuid);
        frozen.remove(uuid);
        WardlyBufferManager.INSTANCE.resetBuffer(uuid);
        executeBanCommand(name);
    }

    private void executeBanCommand(String playerName) {
        String cmd = WardlyConfig.INSTANCE.getBanCommand().replace("%player%", playerName);
        Bukkit.getScheduler().runTask(plugin, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd));
    }

    private static Player resolvePlayer(Entity damager) {
        if (damager instanceof Player p) return p;
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player p) return p;
        return null;
    }

    private static final Particle PARTICLE_CRIT = resolveParticle("CRIT", "FIREWORK");
    private static final Particle PARTICLE_END_ROD = resolveParticle("END_ROD", "FLAME");
    private static final Particle PARTICLE_FLAME = resolveParticle("FLAME");
    private static final Particle PARTICLE_LAVA = resolveParticle("LAVA", "FLAME");
    private static final Particle PARTICLE_EXPLOSION = resolveParticle("EXPLOSION_EMITTER", "EXPLOSION_HUGE", "EXPLOSION");

    private static void spawnSafe(World w, Particle p, Location loc, int count, double ox, double oy, double oz, double extra) {
        if (p != null) w.spawnParticle(p, loc, count, ox, oy, oz, extra);
    }

    private static Particle resolveParticle(String... names) {
        for (String name : names) {
            try { return Particle.valueOf(name); } catch (IllegalArgumentException ignored) {}
        }
        return null;
    }
}
