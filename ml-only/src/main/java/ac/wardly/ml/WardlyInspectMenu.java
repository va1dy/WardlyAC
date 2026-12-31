package ac.wardly.ml;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;

public final class WardlyInspectMenu implements Listener {

    private final WardlyMlPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .executor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "WardlyAC-ML-Inspect");
                t.setDaemon(true);
                return t;
            }))
            .build();

    public static final class Holder implements InventoryHolder {
        public final String target;
        public final int page;
        public final int totalPages;
        public Holder(String target, int page, int totalPages) { this.target = target; this.page = page; this.totalPages = totalPages; }
        @Override public Inventory getInventory() { return null; }
    }

    public WardlyInspectMenu(WardlyMlPlugin plugin) {
        this.plugin = plugin;
    }

    public void open(Player viewer, String targetName, int page) {
        String ws = WardlyConfig.INSTANCE.getWsUrl();
        String base = ws.replaceFirst("^wss://", "https://").replaceFirst("^ws://", "http://").replaceFirst("/ws$", "");
        String url = base + "/api/inspect?player=" + URLEncoder.encode(targetName, StandardCharsets.UTF_8) + "&page=" + Math.max(1, page);
        HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(4))
                .header("Authorization", "Bearer " + WardlyConfig.INSTANCE.getLicenseKey())
                .GET().build();

        http.sendAsync(req, HttpResponse.BodyHandlers.ofString()).whenComplete((res, err) -> {
            if (err != null || res.statusCode() != 200) {
                Bukkit.getScheduler().runTask(plugin, () ->
                        viewer.sendMessage(WardlyCloudClient.mm(WardlyConfig.INSTANCE.getPrefix() + "<#FF5555>Ошибка загрузки /api/inspect</#FF5555>")));
                return;
            }
            JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
            Bukkit.getScheduler().runTask(plugin, () -> show(viewer, json));
        });
    }

    private void show(Player viewer, JsonObject data) {
        String target = data.get("player").getAsString();
        int page = data.get("page").getAsInt();
        int totalPages = data.get("totalPages").getAsInt();
        Inventory inv = Bukkit.createInventory(new Holder(target, page, totalPages), 54,
                WardlyCloudClient.mm("<gradient:#7ED5FF:#6286FF>ML Inspect</gradient> <gray>" + target + " (" + page + "/" + totalPages + ")</gray>"));
        JsonArray blocks = data.getAsJsonArray("blocks");
        for (int i = 0; i < Math.min(45, blocks.size()); i++) {
            JsonObject b = blocks.get(i).getAsJsonObject();
            double maxP = b.get("maxProb").getAsDouble();
            double avgP = b.get("avgProb").getAsDouble();
            int flags = b.get("flags").getAsInt();
            Material mat = flags > 0 || maxP >= 0.85 ? Material.RED_STAINED_GLASS_PANE
                    : (maxP >= 0.55 ? Material.YELLOW_STAINED_GLASS_PANE : Material.LIME_STAINED_GLASS_PANE);
            ItemStack item = new ItemStack(mat);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                meta.displayName(WardlyCloudClient.mm(String.format(Locale.US, "<white>Блок #%d</white> <gray>(max %.1f%%)</gray>", b.get("index").getAsInt(), maxP * 100.0)));
                meta.lore(List.of(
                        WardlyCloudClient.mm(String.format(Locale.US, "<gray>Среднее: <white>%.1f%%</white></gray>", avgP * 100.0)),
                        WardlyCloudClient.mm("<gray>Флагов: <white>" + flags + "</white></gray>")
                ));
                item.setItemMeta(meta);
            }
            inv.setItem(i, item);
        }
        viewer.openInventory(inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (e.getInventory().getHolder() instanceof Holder) e.setCancelled(true);
    }
}
