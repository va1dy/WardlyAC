package ac.grim.grimac.platform.bukkit.wardly;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import ac.grim.grimac.utils.anticheat.MessageUtil;
import ac.grim.grimac.wardly.InspectMenuService;
import ac.grim.grimac.wardly.WardlyConfig;
import ac.grim.grimac.wardly.WardlyMLManager;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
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
import org.bukkit.inventory.meta.SkullMeta;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public class BukkitInspectMenuService implements InspectMenuService, Listener {

    private static final LegacyComponentSerializer LEGACY_HEX = LegacyComponentSerializer.builder()
            .character('§')
            .hexColors()
            .build();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    public static class InspectHolder implements InventoryHolder {
        public final String targetName;
        public final int page;
        public final int totalPages;

        public InspectHolder(String targetName, int page, int totalPages) {
            this.targetName = targetName;
            this.page = page;
            this.totalPages = totalPages;
        }

        @Override
        public Inventory getInventory() {
            return null;
        }
    }

    @Override
    public void openInspectMenu(PlatformPlayer viewer, String targetName, int page) {
        String apiUrl = buildInspectUrl(targetName, page);
        HttpRequest req = HttpRequest.newBuilder(URI.create(apiUrl))
                .timeout(Duration.ofSeconds(4))
                .header("Authorization", "Bearer " + WardlyConfig.INSTANCE.getLicenseKey())
                .GET()
                .build();

        httpClient.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .whenComplete((res, err) -> {
                    try {
                        if (err != null || res.statusCode() != 200) {
                            viewer.sendMessage(mm("<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <#FF5555>Ошибка загрузки истории с облака ("
                                    + (err != null ? err.getMessage() : "HTTP " + res.statusCode()) + ").</#FF5555>"));
                            return;
                        }
                        JsonObject json = JsonParser.parseString(res.body()).getAsJsonObject();
                        Bukkit.getScheduler().runTask(GrimACBukkitLoaderPlugin.LOADER, () -> {
                            try {
                                showInventory(viewer, json);
                            } catch (Throwable t) {
                                t.printStackTrace();
                                viewer.sendMessage(mm("<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <#FF5555>Ошибка GUI: " + t.getMessage() + "</#FF5555>"));
                            }
                        });
                    } catch (Throwable t) {
                        t.printStackTrace();
                        viewer.sendMessage(mm("<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <#FF5555>Ошибка ответа облака: " + t.getMessage() + "</#FF5555>"));
                    }
                });
    }

    private void showInventory(PlatformPlayer viewer, JsonObject data) {
        if (!(viewer.getNative() instanceof Player bukkitViewer)) return;

        String target = data.get("player").getAsString();
        int page = data.get("page").getAsInt();
        int totalPages = data.get("totalPages").getAsInt();
        int totalWindows = data.get("totalWindows").getAsInt();
        int totalFlags = data.get("totalFlags").getAsInt();
        double overallAvg = data.get("overallAvg").getAsDouble() * 100.0;
        double overallMax = data.get("overallMax").getAsDouble() * 100.0;
        JsonArray blocks = data.getAsJsonArray("blocks");

        InspectHolder holder = new InspectHolder(target, page, totalPages);
        String title = legacy(String.format(
                "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <#1E293B>%s</#1E293B> <#555555>(%d/%d)</#555555>",
                target, page, totalPages));
        Inventory inv = Bukkit.createInventory(holder, 54, title);

        long now = System.currentTimeMillis();
        for (int i = 0; i < Math.min(45, blocks.size()); i++) {
            JsonObject b = blocks.get(i).getAsJsonObject();
            int index = b.get("index").getAsInt();
            int count = b.get("count").getAsInt();
            double avgPct = b.get("avgProb").getAsDouble() * 100.0;
            double maxPct = b.get("maxProb").getAsDouble() * 100.0;
            int flags = b.get("flags").getAsInt();
            long newestAt = b.get("newestAt").getAsLong();

            Material mat;
            String grad;
            if (avgPct <= 25.0) {
                mat = Material.LIME_STAINED_GLASS_PANE;
                grad = "<gradient:#4ADE80:#22C55E>";
            } else if (avgPct <= 50.0) {
                mat = Material.YELLOW_STAINED_GLASS_PANE;
                grad = "<gradient:#FDE047:#EAB308>";
            } else if (avgPct <= 79.0) {
                mat = Material.ORANGE_STAINED_GLASS_PANE;
                grad = "<gradient:#FB923C:#EA580C>";
            } else {
                mat = Material.RED_STAINED_GLASS_PANE;
                grad = "<gradient:#F87171:#DC2626>";
            }

            ItemStack pane = new ItemStack(mat);
            ItemMeta meta = pane.getItemMeta();
            if (meta != null) {
                meta.setDisplayName(legacy(String.format("%sБлок #%d</gradient> <#555555>»</#555555> <white>%.1f%%</white>", grad, index, avgPct)));
                List<String> lore = new ArrayList<>();
                lore.add(legacy("<gray>Время:</gray> <white>" + formatAgo(now - newestAt) + "</white>"));
                lore.add(legacy(String.format("<gray>Среднее (10 окон):</gray> %s%.1f%%</gradient>", grad, avgPct)));
                lore.add(legacy(String.format("<gray>Пик:</gray> <white>%.1f%%</white>", maxPct)));
                lore.add(legacy(String.format("<gray>Флагов:</gray> <#FF5555>%d</#FF5555><#555555>/</#555555><gray>%d</gray>", flags, count)));
                meta.setLore(lore);
                pane.setItemMeta(meta);
            }
            inv.setItem(i, pane);
        }

        ItemStack filler = namedItem(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int s = 45; s < 54; s++) {
            inv.setItem(s, filler);
        }

        if (page > 1) {
            inv.setItem(45, namedItem(Material.ARROW, "<gradient:#7ED5FF:#6286FF>« Предыдущая стр.</gradient>"));
        }
        if (page < totalPages) {
            inv.setItem(53, namedItem(Material.ARROW, "<gradient:#7ED5FF:#6286FF>Следующая стр. »</gradient>"));
        }

        ItemStack legend = new ItemStack(Material.BOOK);
        ItemMeta legMeta = legend.getItemMeta();
        if (legMeta != null) {
            legMeta.setDisplayName(legacy("<gradient:#7ED5FF:#6286FF>ʟᴇɢᴇɴᴅ</gradient> <#555555>»</#555555> <white>Шкала ᴍʟ</white>"));
            legMeta.setLore(List.of(
                    legacy("<#4ADE80>■ 0–25%</#4ADE80> <gray>Чисто / Легит</gray>"),
                    legacy("<#FDE047>■ 26–50%</#FDE047> <gray>Низкий риск</gray>"),
                    legacy("<#FB923C>■ 51–79%</#FB923C> <gray>Подозрительно</gray>"),
                    legacy("<#F87171>■ 80–100%</#F87171> <gray>Высокий риск чита</gray>")
            ));
            legend.setItemMeta(legMeta);
        }
        inv.setItem(47, legend);

        inv.setItem(51, namedItem(Material.NETHER_STAR, "<gradient:#7ED5FF:#6286FF>↻ Обновить</gradient>"));

        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta skullMeta = (SkullMeta) head.getItemMeta();
        if (skullMeta != null) {
            Player onlineTarget = Bukkit.getPlayerExact(target);
            if (onlineTarget != null) {
                skullMeta.setOwningPlayer(onlineTarget);
            }
            skullMeta.setDisplayName(legacy("<gradient:#7ED5FF:#6286FF>" + target + "</gradient> <#555555>»</#555555> <gradient:#C084FC:#6286FF>ᴍʟ ɪɴsᴘᴇᴄᴛ</gradient>"));
            List<String> lore = new ArrayList<>();
            if (totalWindows == 0) {
                lore.add(legacy("<gray>Нет записанных боевых окон.</gray>"));
            } else {
                lore.add(legacy(String.format("<gray>Всего окон:</gray> <white>%d</white>", totalWindows)));
                lore.add(legacy(String.format("<gray>Средний шанс:</gray> <#8BA6FF>%.1f%%</#8BA6FF>", overallAvg)));
                lore.add(legacy(String.format("<gray>Максимальный:</gray> <#FF5555>%.1f%%</#FF5555>", overallMax)));
                lore.add(legacy(String.format("<gray>Всего флагов:</gray> <#FF5555>%d</#FF5555>", totalFlags)));
            }
            lore.add("");
            lore.add(legacy("<gradient:#FFD166:#F77F00>ЛКМ</gradient> <#555555>»</#555555> <gray>Наблюдать (/ac spectate)</gray>"));
            skullMeta.setLore(lore);
            head.setItemMeta(skullMeta);
        }
        inv.setItem(49, head);

        bukkitViewer.openInventory(inv);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof InspectHolder holder)) return;
        event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player player)) return;
        int slot = event.getRawSlot();
        PlatformPlayer pp = GrimAPI.INSTANCE.getPlatformPlayerFactory().getFromNativePlayerType(player);
        if (slot == 45 && holder.page > 1) {
            openInspectMenu(pp, holder.targetName, holder.page - 1);
        } else if (slot == 53 && holder.page < holder.totalPages) {
            openInspectMenu(pp, holder.targetName, holder.page + 1);
        } else if (slot == 51) {
            openInspectMenu(pp, holder.targetName, holder.page);
        } else if (slot == 49) {
            player.closeInventory();
            player.performCommand("ac spectate " + holder.targetName);
        }
    }

    private static String legacy(String miniMessage) {
        String s = LEGACY_HEX.serialize(mm(miniMessage));
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            if (i + 7 < s.length() && s.charAt(i) == '§' && s.charAt(i + 1) == '#') {
                String hex = s.substring(i + 2, i + 8);
                if (hex.matches("[0-9a-fA-F]{6}")) {
                    out.append("§x");
                    for (int j = 0; j < 6; j++) {
                        out.append('§').append(hex.charAt(j));
                    }
                    i += 7;
                    continue;
                }
            }
            out.append(s.charAt(i));
        }
        return out.toString();
    }

    private static Component mm(String miniMessage) {
        return MessageUtil.miniMessage(miniMessage).decoration(TextDecoration.ITALIC, false);
    }

    private static ItemStack namedItem(Material mat, String miniMessage) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(legacy(miniMessage));
            item.setItemMeta(meta);
        }
        return item;
    }

    private static String formatAgo(long diffMs) {
        long sec = Math.max(0, diffMs / 1000);
        if (sec < 60) return sec + "с назад";
        long min = sec / 60;
        if (min < 60) return min + "м назад";
        long hrs = min / 60;
        return hrs + "ч назад";
    }

    private static String buildInspectUrl(String targetName, int page) {
        String wsUrl = WardlyConfig.INSTANCE.getWsUrl();
        String base = wsUrl
                .replaceFirst("^wss://", "https://")
                .replaceFirst("^ws://", "http://")
                .replaceFirst("/ws/?$", "");
        String playerEnc = URLEncoder.encode(targetName, StandardCharsets.UTF_8);
        return base + "/api/inspect?player=" + playerEnc + "&page=" + page;
    }
}
