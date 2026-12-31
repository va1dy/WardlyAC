package ac.grim.grimac.platform.bukkit.wardly;

import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import ac.grim.grimac.utils.anticheat.LogUtil;
import ac.grim.grimac.utils.anticheat.MessageUtil;
import ac.grim.grimac.wardly.PunishmentService;
import ac.grim.grimac.wardly.WardlyBufferManager;
import ac.grim.grimac.wardly.WardlyConfig;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.md_5.bungee.api.ChatMessageType;
import net.md_5.bungee.api.chat.TextComponent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.FallingBlock;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public class BukkitPunishmentService implements PunishmentService, Listener {

    private static final LegacyComponentSerializer LEGACY_HEX = LegacyComponentSerializer.builder()
            .character('§')
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private final Set<UUID> banning = ConcurrentHashMap.newKeySet();
    private final Set<UUID> frozen = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> notifyCooldowns = new ConcurrentHashMap<>();

    private static final Particle PARTICLE_EXPLOSION = resolveParticle("EXPLOSION_EMITTER", "EXPLOSION_HUGE");
    private static final Particle PARTICLE_SMOKE = resolveParticle("LARGE_SMOKE", "SMOKE_LARGE");
    private static final Particle PARTICLE_FLAME = resolveParticle("FLAME");
    private static final Particle PARTICLE_LAVA = resolveParticle("LAVA");
    private static final Particle PARTICLE_SOUL = resolveParticle("SOUL_FIRE_FLAME", "FLAME");
    private static final Particle PARTICLE_END_ROD = resolveParticle("END_ROD");
    private static final Particle PARTICLE_SPARK = resolveParticle("CRIT", "FIREWORK");

    private static Particle resolveParticle(String... names) {
        for (String name : names) {
            try {
                return Particle.valueOf(name);
            } catch (IllegalArgumentException ignored) {
            }
        }
        return Particle.FLAME;
    }

    @Override
    public boolean isBanning(UUID uuid) {
        return uuid != null && banning.contains(uuid);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        if (!cfg.isPunishmentsEnabled()) return;

        Player attacker = resolvePlayerAttacker(event.getDamager());
        Player victim = event.getEntity() instanceof Player p ? p : null;

        // Block combat interactions while a ban animation is playing
        if ((attacker != null && banning.contains(attacker.getUniqueId()))
                || (victim != null && banning.contains(victim.getUniqueId()))) {
            event.setCancelled(true);
            return;
        }

        double reducePct = 0.0;
        double boostPct = 0.0;

        // Attacker is flagged -> reduce outgoing damage (and optional lag mitigation)
        if (attacker != null) {
            int atkBuf = WardlyBufferManager.INSTANCE.getBuffer(attacker.getUniqueId());
            if (atkBuf > 0) {
                if (WardlyBufferManager.INSTANCE.shouldLagMitigate(atkBuf)
                        && ThreadLocalRandom.current().nextDouble() < cfg.getLagMitigationChance()) {
                    event.setCancelled(true);
                    attacker.playSound(attacker.getLocation(), "block.note_block.bass", 0.4f, 0.6f);
                    if (victim != null) {
                        notifyOpponent(victim, WardlyBufferManager.INSTANCE.getDamageReducePercent(atkBuf), 0.0);
                    }
                    return;
                }
                reducePct = WardlyBufferManager.INSTANCE.getDamageReducePercent(atkBuf);
                if (reducePct > 0.0) {
                    event.setDamage(Math.max(0.0, event.getDamage() * (1.0 - reducePct / 100.0)));
                }
            }
        }

        // Victim is flagged -> increase incoming damage
        if (victim != null) {
            int vicBuf = WardlyBufferManager.INSTANCE.getBuffer(victim.getUniqueId());
            if (vicBuf > 0) {
                boostPct = WardlyBufferManager.INSTANCE.getDamageIncreasePercent(vicBuf);
                if (boostPct > 0.0) {
                    event.setDamage(event.getDamage() * (1.0 + boostPct / 100.0));
                }
            }
        }

        // Help legit opponents by notifying them when fighting a flagged player
        if (cfg.isNotifyOpponentEnabled() && attacker != null && victim != null) {
            if (reducePct > 0.0) {
                int vicAtkBuf = WardlyBufferManager.INSTANCE.getBuffer(attacker.getUniqueId());
                double victimBoostVsAtk = WardlyBufferManager.INSTANCE.getDamageIncreasePercent(vicAtkBuf);
                notifyOpponent(victim, reducePct, victimBoostVsAtk);
            }
            if (boostPct > 0.0) {
                int vicBuf = WardlyBufferManager.INSTANCE.getBuffer(victim.getUniqueId());
                double atkReduceFromVic = WardlyBufferManager.INSTANCE.getDamageReducePercent(vicBuf);
                notifyOpponent(attacker, atkReduceFromVic, boostPct);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onAnyDamageWhileBanning(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player p && banning.contains(p.getUniqueId())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMoveWhileFrozen(PlayerMoveEvent event) {
        if (!frozen.contains(event.getPlayer().getUniqueId())) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        // Lock horizontal X/Z and upward jump, but allow falling down to the ground so player doesn't hang in mid-air
        if (from.getX() != to.getX() || from.getZ() != to.getZ() || to.getY() > from.getY()) {
            Location lock = to.clone();
            lock.setX(from.getX());
            lock.setZ(from.getZ());
            if (to.getY() > from.getY()) {
                lock.setY(from.getY());
            }
            event.setTo(lock);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        notifyCooldowns.remove(uuid);
        frozen.remove(uuid);
    }

    private Player resolvePlayerAttacker(Entity damager) {
        if (damager instanceof Player p) return p;
        if (damager instanceof Projectile proj && proj.getShooter() instanceof Player p) return p;
        return null;
    }

    private void notifyOpponent(Player opponent, double reducePct, double boostPct) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        long now = System.currentTimeMillis();
        Long last = notifyCooldowns.get(opponent.getUniqueId());
        if (last != null && (now - last) < cfg.getNotifyOpponentCooldownMs()) {
            return;
        }
        notifyCooldowns.put(opponent.getUniqueId(), now);

        String template;
        if (reducePct > 0.0 && boostPct > 0.0) {
            template = cfg.getNotifyOpponentBoostMsg();
        } else if (boostPct > 0.0) {
            template = cfg.getNotifyOpponentOnlyBoostMsg();
        } else {
            template = cfg.getNotifyOpponentMsg();
        }

        String rendered = template
                .replace("%reduce%", String.format(Locale.US, "%.0f", reducePct))
                .replace("%boost%", String.format(Locale.US, "%.0f", boostPct));

        if ("chat".equals(cfg.getNotifyOpponentMode())) {
            opponent.sendMessage(LEGACY_HEX.serialize(MessageUtil.miniMessage(rendered)));
        } else {
            Component comp = MessageUtil.miniMessage(rendered);
            opponent.spigot().sendMessage(ChatMessageType.ACTION_BAR, TextComponent.fromLegacyText(LEGACY_HEX.serialize(comp)));
        }
    }

    @Override
    public void triggerBan(UUID uuid, String playerName, String check, String animationOverride) {
        if (uuid == null || !banning.add(uuid)) return;

        Runnable task = () -> {
            Player player = Bukkit.getPlayer(uuid);
            String anim = (animationOverride != null && !animationOverride.isBlank())
                    ? animationOverride.toLowerCase(Locale.ROOT)
                    : WardlyConfig.INSTANCE.getBanAnimation();

            if (player == null || !player.isOnline() || "none".equals(anim)) {
                finishBan(uuid, playerName, check, player, false);
                return;
            }

            switch (anim) {
                case "levitate", "launch" -> playLevitateAnimation(player, check);
                case "lightning" -> playLightningAnimation(player, check);
                case "meteor" -> playMeteorAnimation(player, check);
                default -> finishBan(uuid, playerName, check, player, false);
            }
        };

        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            Bukkit.getScheduler().runTask(GrimACBukkitLoaderPlugin.LOADER, task);
        }
    }

    private void playMeteorAnimation(Player player, String check) {
        UUID uuid = player.getUniqueId();
        String playerName = player.getName();
        World world = player.getWorld();
        Location target = player.getLocation().clone();
        frozen.add(uuid);

        // Spawn 13 blocks ahead of player's facing direction and 14 blocks up (45-deg diagonal) so everyone clearly sees it
        Vector lookHoriz = target.getDirection().setY(0);
        if (lookHoriz.lengthSquared() < 1e-4) {
            lookHoriz = new Vector(1, 0, 0);
        } else {
            lookHoriz.normalize();
        }
        Location start = target.clone().add(lookHoriz.clone().multiply(13.0)).add(0.0, 14.0, 0.0);

        // Build a 3-block flaming meteor cluster (magma core + obsidian chunks)
        List<FallingBlock> meteorBlocks = new ArrayList<>();
        double[][] offsets = {{0, 0, 0}, {0.65, 0.3, 0}, {-0.65, 0.2, 0.4}, {0.1, -0.5, -0.6}};
        Material[] mats = {Material.MAGMA_BLOCK, Material.OBSIDIAN, Material.MAGMA_BLOCK, Material.NETHERRACK};
        for (int i = 0; i < offsets.length; i++) {
            try {
                FallingBlock fb = world.spawnFallingBlock(
                        start.clone().add(offsets[i][0], offsets[i][1], offsets[i][2]),
                        mats[i].createBlockData()
                );
                fb.setDropItem(false);
                fb.setHurtEntities(false);
                fb.setGravity(false);
                meteorBlocks.add(fb);
            } catch (Throwable ignored) {
            }
        }

        world.playSound(target, "entity.wither.spawn", 1.0f, 0.7f);
        final int flightTicks = 44; // ~2.2s visible approach
        final int postImpactDelay = 12; // 0.6s after explosion so players see explosion & loot fly before ban

        new BukkitRunnable() {
            int ticks = 0;
            boolean impacted = false;

            @Override
            public void run() {
                if (!player.isOnline()) {
                    cleanupMeteor();
                    finishBan(uuid, playerName, check, null, impacted);
                    cancel();
                    return;
                }

                ticks++;
                if (!impacted) {
                    // Ease-in acceleration toward the player's current location
                    double progress = Math.min(1.0, (double) ticks / flightTicks);
                    double eased = progress * progress;
                    Location impactTarget = player.getLocation().clone().add(0, 0.6, 0);
                    Vector curVec = start.toVector().multiply(1.0 - eased).add(impactTarget.toVector().multiply(eased));
                    Location current = curVec.toLocation(world);

                    for (int i = 0; i < meteorBlocks.size(); i++) {
                        FallingBlock fb = meteorBlocks.get(i);
                        if (fb.isValid()) {
                            fb.teleport(current.clone().add(offsets[i][0], offsets[i][1], offsets[i][2]));
                            fb.setTicksLived(1);
                        }
                    }

                    // Thick fiery core + smoke tail
                    world.spawnParticle(PARTICLE_FLAME, current, 35, 0.9, 0.9, 0.9, 0.06);
                    world.spawnParticle(PARTICLE_SMOKE, current, 20, 1.0, 1.0, 1.0, 0.03);
                    world.spawnParticle(PARTICLE_LAVA, current, 10, 0.7, 0.7, 0.7, 0.04);

                    // Shrinking glowing target ring on ground
                    Location ringCenter = player.getLocation().clone().add(0, 0.18, 0);
                    double radius = 3.2 * (1.0 - progress) + 0.6;
                    for (int i = 0; i < 16; i++) {
                        double angle = (Math.PI * 2 * i / 16.0) + ticks * 0.22;
                        world.spawnParticle(PARTICLE_FLAME,
                                ringCenter.getX() + Math.cos(angle) * radius,
                                ringCenter.getY(),
                                ringCenter.getZ() + Math.sin(angle) * radius,
                                1, 0, 0, 0, 0);
                    }

                    if (ticks % 7 == 0) {
                        world.playSound(current, "entity.blaze.shoot", 1.1f, 0.55f);
                    }

                    if (ticks >= flightTicks) {
                        impacted = true;
                        cleanupMeteor();
                        Location impact = player.getLocation().clone();
                        world.strikeLightningEffect(impact);
                        spawnCosmeticExplosion(impact);
                        spawnShockwaveRing(impact, 3.8);
                        if (WardlyConfig.INSTANCE.isBanDropItems()) {
                            scatterItems(player, impact, WardlyConfig.INSTANCE.getBanDropRadius());
                        }
                    }
                } else if (ticks >= flightTicks + postImpactDelay) {
                    finishBan(uuid, playerName, check, player, true);
                    cancel();
                }
            }

            private void cleanupMeteor() {
                for (FallingBlock fb : meteorBlocks) {
                    if (fb != null && fb.isValid()) {
                        fb.remove();
                    }
                }
                meteorBlocks.clear();
            }
        }.runTaskTimer(GrimACBukkitLoaderPlugin.LOADER, 1L, 1L);
    }

    private void playLevitateAnimation(Player player, String check) {
        UUID uuid = player.getUniqueId();
        String playerName = player.getName();
        World world = player.getWorld();
        Location base = player.getLocation().clone();
        List<ItemStack> pendingDrops = WardlyConfig.INSTANCE.isBanDropItems()
                ? extractInventoryItems(player)
                : Collections.emptyList();
        double dropRadius = WardlyConfig.INSTANCE.getBanDropRadius();

        boolean oldAllowFlight = player.getAllowFlight();
        player.setAllowFlight(true);
        player.setFlying(true);
        world.playSound(base, "entity.phantom.ambient", 1.2f, 0.6f);

        final int flightTicks = 64; // ~3.2s slow rise
        final int postExplodeDelay = 10;
        final int dropInterval = pendingDrops.isEmpty() ? 999 : Math.max(2, flightTicks / Math.min(flightTicks, pendingDrops.size() + 2));

        new BukkitRunnable() {
            int ticks = 0;
            int dropCursor = 0;
            boolean exploded = false;

            @Override
            public void run() {
                if (!player.isOnline()) {
                    dropRemaining(base, pendingDrops, dropCursor, dropRadius);
                    finishBan(uuid, playerName, check, null, true);
                    cancel();
                    return;
                }

                ticks++;
                if (!exploded) {
                    double rise = Math.min(8.5, ticks * 0.13);
                    Location next = base.clone().add(0, rise, 0);
                    next.setYaw(player.getLocation().getYaw());
                    next.setPitch(player.getLocation().getPitch());
                    player.teleport(next);

                    double spiralAngle = ticks * 0.50;
                    for (int i = 0; i < 3; i++) {
                        double a = spiralAngle + i * (Math.PI * 2.0 / 3.0);
                        world.spawnParticle(PARTICLE_SOUL,
                                next.getX() + Math.cos(a) * 1.2,
                                next.getY() + 0.5,
                                next.getZ() + Math.sin(a) * 1.2,
                                2, 0.05, 0.05, 0.05, 0.01);
                    }
                    world.spawnParticle(PARTICLE_END_ROD, next.clone().add(0, 0.3, 0), 4, 0.45, 0.3, 0.45, 0.02);

                    if (!pendingDrops.isEmpty() && ticks % dropInterval == 0 && dropCursor < pendingDrops.size()) {
                        spawnScatteredItem(world, next, pendingDrops.get(dropCursor++), dropRadius);
                        world.playSound(next, "entity.item.pickup", 0.8f, 1.4f);
                    }

                    if (ticks >= flightTicks) {
                        exploded = true;
                        dropRemaining(next, pendingDrops, dropCursor, dropRadius);
                        world.strikeLightningEffect(next);
                        spawnCosmeticExplosion(next);
                        spawnShockwaveRing(next, 3.5);
                        try {
                            player.setFlying(false);
                            player.setAllowFlight(oldAllowFlight);
                        } catch (Throwable ignored) {
                        }
                    }
                } else if (ticks >= flightTicks + postExplodeDelay) {
                    finishBan(uuid, playerName, check, player, true);
                    cancel();
                }
            }
        }.runTaskTimer(GrimACBukkitLoaderPlugin.LOADER, 1L, 1L);
    }

    private void spawnShockwaveRing(Location center, double radius) {
        World world = center.getWorld();
        if (world == null) return;
        for (int i = 0; i < 28; i++) {
            double angle = (Math.PI * 2.0 * i) / 28.0;
            world.spawnParticle(PARTICLE_FLAME,
                    center.getX() + Math.cos(angle) * radius,
                    center.getY() + 0.4,
                    center.getZ() + Math.sin(angle) * radius,
                    2, 0.1, 0.1, 0.1, 0.08);
        }
    }

    private void playLightningAnimation(Player player, String check) {
        UUID uuid = player.getUniqueId();
        String playerName = player.getName();
        World world = player.getWorld();
        Location center = player.getLocation().clone();
        frozen.add(uuid);

        final int totalSteps = 5;
        new BukkitRunnable() {
            int step = 0;

            @Override
            public void run() {
                if (!player.isOnline()) {
                    finishBan(uuid, playerName, check, null, false);
                    cancel();
                    return;
                }

                step++;
                if (step < totalSteps) {
                    double r = 3.5 * (1.0 - (double) step / totalSteps) + 0.4;
                    double angle = step * 1.3;
                    Location bolt = center.clone().add(Math.cos(angle) * r, 0, Math.sin(angle) * r);
                    world.strikeLightningEffect(bolt);
                    world.spawnParticle(PARTICLE_SPARK, bolt.clone().add(0, 1, 0), 15, 0.4, 0.8, 0.4, 0.1);
                } else {
                    Location impact = player.getLocation().clone();
                    world.strikeLightningEffect(impact);
                    spawnCosmeticExplosion(impact);
                    if (WardlyConfig.INSTANCE.isBanDropItems()) {
                        scatterItems(player, impact, WardlyConfig.INSTANCE.getBanDropRadius());
                    }
                    finishBan(uuid, playerName, check, player, true);
                    cancel();
                }
            }
        }.runTaskTimer(GrimACBukkitLoaderPlugin.LOADER, 1L, 8L);
    }

    private void spawnCosmeticExplosion(Location loc) {
        World world = loc.getWorld();
        if (world == null || !WardlyConfig.INSTANCE.isBanExplode()) return;
        world.spawnParticle(PARTICLE_EXPLOSION, loc.clone().add(0, 1, 0), 2, 0.5, 0.5, 0.5, 0.0);
        world.spawnParticle(PARTICLE_SMOKE, loc.clone().add(0, 0.8, 0), 25, 1.4, 0.9, 1.4, 0.05);
        world.spawnParticle(PARTICLE_FLAME, loc.clone().add(0, 0.8, 0), 30, 1.2, 0.8, 1.2, 0.12);
        world.playSound(loc, "entity.generic.explode", 1.5f, 0.8f);
    }

    private List<ItemStack> extractInventoryItems(Player player) {
        List<ItemStack> items = new ArrayList<>();
        PlayerInventory inv = player.getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack item = inv.getItem(i);
            if (item != null && item.getType() != Material.AIR) {
                items.add(item.clone());
                inv.setItem(i, null);
            }
        }
        player.updateInventory();
        return items;
    }

    private void scatterItems(Player player, Location origin, double radius) {
        World world = origin.getWorld();
        if (world == null) return;
        List<ItemStack> items = extractInventoryItems(player);
        for (ItemStack item : items) {
            spawnScatteredItem(world, origin, item, radius);
        }
    }

    private void dropRemaining(Location origin, List<ItemStack> items, int startIndex, double radius) {
        World world = origin.getWorld();
        if (world == null) return;
        for (int i = startIndex; i < items.size(); i++) {
            spawnScatteredItem(world, origin, items.get(i), radius);
        }
    }

    private void spawnScatteredItem(World world, Location origin, ItemStack stack, double radius) {
        Location spawnLoc = origin.clone().add(0, 0.8, 0);
        Item dropped = world.dropItem(spawnLoc, stack);
        dropped.setPickupDelay(20);
        double angle = ThreadLocalRandom.current().nextDouble(0.0, Math.PI * 2.0);
        double speed = Math.min(0.95, 0.18 + (radius * 0.08) * ThreadLocalRandom.current().nextDouble(0.5, 1.2));
        double vy = ThreadLocalRandom.current().nextDouble(0.28, 0.55);
        dropped.setVelocity(new Vector(Math.cos(angle) * speed, vy, Math.sin(angle) * speed));
    }

    private void finishBan(UUID uuid, String playerName, String check, Player player, boolean alreadyDropped) {
        frozen.remove(uuid);
        banning.remove(uuid);
        WardlyBufferManager.INSTANCE.resetBuffer(uuid);

        if (!alreadyDropped && player != null && player.isOnline() && WardlyConfig.INSTANCE.isBanDropItems()) {
            scatterItems(player, player.getLocation(), WardlyConfig.INSTANCE.getBanDropRadius());
        }

        WardlyConfig cfg = WardlyConfig.INSTANCE;
        String cmd = cfg.getBanCommand()
                .replace("%player%", playerName)
                .replace("%check%", check != null ? check : "ML.Combat");

        if (cmd.startsWith("/")) {
            cmd = cmd.substring(1);
        }

        LogUtil.info("[WardlyAC | Punishments] Executing ban for " + playerName + " (" + check + "): /" + cmd);
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd);

        if (cfg.isBanBroadcast()) {
            String bc = cfg.getBanBroadcastMsg()
                    .replace("%player%", playerName)
                    .replace("%check%", check != null ? check : "ML.Combat");
            String legacy = LEGACY_HEX.serialize(MessageUtil.miniMessage(bc));
            for (Player online : Bukkit.getOnlinePlayers()) {
                online.sendMessage(legacy);
            }
        }
    }
}
