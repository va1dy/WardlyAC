package ac.wardly.ml;

import com.github.retrooper.packetevents.PacketEvents;
import io.github.retrooper.packetevents.factory.spigot.SpigotPacketEventsBuilder;
import org.bukkit.Bukkit;
import org.bukkit.command.PluginCommand;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.java.JavaPlugin;

public final class WardlyMlPlugin extends JavaPlugin {

    private WardlyCloudClient cloudClient;
    private WardlyCombatTracker combatTracker;
    private WardlyPunishmentService punishmentService;
    private WardlyInspectMenu inspectMenu;

    @Override
    public void onLoad() {
        PacketEvents.setAPI(SpigotPacketEventsBuilder.build(this));
        PacketEvents.getAPI().getSettings().checkForUpdates(false).bStats(false);
        PacketEvents.getAPI().load();
    }

    @Override
    public void onEnable() {
        WardlyConfig.INSTANCE.reload();
        this.cloudClient = new WardlyCloudClient(this);
        this.combatTracker = new WardlyCombatTracker(cloudClient);
        this.punishmentService = new WardlyPunishmentService(this);
        this.inspectMenu = new WardlyInspectMenu(this);

        PacketEvents.getAPI().getEventManager().registerListener(new WardlyPacketListener(combatTracker));
        PacketEvents.getAPI().init();

        Bukkit.getPluginManager().registerEvents(punishmentService, this);
        Bukkit.getPluginManager().registerEvents(inspectMenu, this);

        // Seed existing entities on hot-reload
        for (var world : Bukkit.getWorlds()) {
            for (Entity e : world.getEntities()) combatTracker.seedFromBukkitEntity(e);
        }

        WardlyCommandExecutor exec = new WardlyCommandExecutor(this);
        PluginCommand cmd = getCommand("wardlyac");
        if (cmd != null) {
            cmd.setExecutor(exec);
            cmd.setTabCompleter(exec);
        }

        cloudClient.connect();
        getLogger().info("[WardlyAC | Pure ML] Enabled (standalone ML-only edition, zero Grim code).");
    }

    @Override
    public void onDisable() {
        if (cloudClient != null) cloudClient.close();
        try {
            PacketEvents.getAPI().terminate();
        } catch (Throwable ignored) {
        }
    }

    public WardlyCloudClient getCloudClient() { return cloudClient; }
    public WardlyCombatTracker getCombatTracker() { return combatTracker; }
    public WardlyPunishmentService getPunishmentService() { return punishmentService; }
    public WardlyInspectMenu getInspectMenu() { return inspectMenu; }
}
