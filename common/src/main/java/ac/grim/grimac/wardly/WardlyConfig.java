package ac.grim.grimac.wardly;

import ac.grim.grimac.utils.anticheat.LogUtil;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class WardlyConfig {

    private static final Path FILE_PATH = Path.of("plugins", "WardlyAC", "wardly.yml");
    private static final Path LEGACY_PROPS = Path.of("plugins", "WardlyAC", "wardly-cloud.properties");
    public static final WardlyConfig INSTANCE = new WardlyConfig();

    private Map<String, Object> root = new LinkedHashMap<>();

    private WardlyConfig() {
        reload();
    }

    @SuppressWarnings("unchecked")
    public synchronized void reload() {
        if (!Files.exists(FILE_PATH)) {
            root = defaultConfig();
            migrateLegacyProps();
            save();
            return;
        }
        try (InputStream in = Files.newInputStream(FILE_PATH)) {
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(in);
            if (loaded instanceof Map<?, ?> map) {
                root = (Map<String, Object>) map;
            } else {
                root = defaultConfig();
            }
        } catch (Exception e) {
            LogUtil.warn("[WardlyAC] Failed to load wardly.yml: " + e.getMessage());
            root = defaultConfig();
        }
    }

    public static final String CLOUD_WS_URL = "wss://wardlyac.wairon.qzz.io/ws";

    @SuppressWarnings("unchecked")
    private void migrateLegacyProps() {
        if (!Files.exists(LEGACY_PROPS)) return;
        java.util.Properties props = new java.util.Properties();
        try (InputStream in = Files.newInputStream(LEGACY_PROPS)) {
            props.load(in);
            Map<String, Object> cloud = (Map<String, Object>) root.computeIfAbsent("cloud", k -> new LinkedHashMap<>());
            if (props.getProperty("license-key") != null) cloud.put("license-key", props.getProperty("license-key"));
        } catch (IOException ignored) {
        }
    }

    public synchronized void save() {
        try {
            Files.createDirectories(FILE_PATH.getParent());
            DumperOptions opts = new DumperOptions();
            opts.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            opts.setPrettyFlow(true);
            opts.setAllowUnicode(true);
            Yaml yaml = new Yaml(opts);
            try (Writer writer = Files.newBufferedWriter(FILE_PATH, StandardCharsets.UTF_8)) {
                yaml.dump(root, writer);
            }
        } catch (IOException e) {
            LogUtil.warn("[WardlyAC] Failed to save wardly.yml: " + e.getMessage());
        }
    }

    @SuppressWarnings("unchecked")
    public synchronized void setCloudValue(String key, String value) {
        Map<String, Object> cloud = (Map<String, Object>) root.computeIfAbsent("cloud", k -> new LinkedHashMap<>());
        cloud.put(key, value);
        save();
    }

    public String getWsUrl() {
        String sysOverride = System.getProperty("wardlyac.wsUrl");
        return (sysOverride != null && !sysOverride.isBlank()) ? sysOverride.trim() : CLOUD_WS_URL;
    }

    public String getLicenseKey() {
        return getString("cloud.license-key", "").trim();
    }

    public String getSelectedModel() {
        return getString("cloud.model", "auto").trim().toLowerCase(java.util.Locale.ROOT);
    }

    public synchronized void setSelectedModel(String model) {
        String norm = (model == null || model.isBlank()) ? "auto" : model.trim().toLowerCase(java.util.Locale.ROOT);
        setCloudValue("model", norm);
    }

    public boolean isTelemetryEnabled() {
        return getBoolean("telemetry.enabled", true);
    }

    @SuppressWarnings("unchecked")
    public synchronized void setTelemetryEnabled(boolean enabled) {
        Map<String, Object> tel = (Map<String, Object>) root.computeIfAbsent("telemetry", k -> new LinkedHashMap<>());
        tel.put("enabled", enabled);
        save();
    }

    // --- Buffer (VL) settings ---
    public boolean isBufferEnabled() {
        return getBoolean("buffer.enabled", true);
    }

    public int getBufferDecayAmount() {
        return Math.max(1, getInt("buffer.decay-amount", 1));
    }

    public long getBufferDecayIntervalMs() {
        return Math.max(10L, getInt("buffer.decay-interval-seconds", 60)) * 1000L;
    }

    public int getBufferMax() {
        return Math.max(1, getInt("buffer.max-buffer", 50));
    }

    // --- Punishments settings ---
    public boolean isPunishmentsEnabled() {
        return getBoolean("punishments.enabled", true);
    }

    public boolean isDamageReduceEnabled() {
        return getBoolean("punishments.damage-reduce.enabled", true);
    }

    public int getDamageReduceBuffer() {
        return Math.max(1, getInt("punishments.damage-reduce.buffer", 10));
    }

    public double getDamageReducePercent() {
        return Math.max(0.0, Math.min(95.0, getDouble("punishments.damage-reduce.percent", 40.0)));
    }

    public double getDamageReduceScalePerBuffer() {
        return Math.max(0.0, getDouble("punishments.damage-reduce.scale-per-buffer", 5.0));
    }

    public double getDamageReduceMaxPercent() {
        return Math.max(0.0, Math.min(95.0, getDouble("punishments.damage-reduce.max-percent", 80.0)));
    }

    public boolean isDamageIncreaseEnabled() {
        return getBoolean("punishments.damage-increase.enabled", true);
    }

    public int getDamageIncreaseBuffer() {
        return Math.max(1, getInt("punishments.damage-increase.buffer", 20));
    }

    public double getDamageIncreasePercent() {
        return Math.max(0.0, getDouble("punishments.damage-increase.percent", 30.0));
    }

    public double getDamageIncreaseScalePerBuffer() {
        return Math.max(0.0, getDouble("punishments.damage-increase.scale-per-buffer", 5.0));
    }

    public double getDamageIncreaseMaxPercent() {
        return Math.max(0.0, getDouble("punishments.damage-increase.max-percent", 100.0));
    }

    public boolean isLagMitigationEnabled() {
        return getBoolean("punishments.lag.enabled", true);
    }

    public int getLagMitigationBuffer() {
        return Math.max(1, getInt("punishments.lag.buffer", 30));
    }

    public double getLagMitigationChance() {
        return Math.max(0.0, Math.min(0.9, getDouble("punishments.lag.chance", 0.25)));
    }

    public boolean isBanEnabled() {
        return getBoolean("punishments.ban.enabled", true);
    }

    public int getBanBuffer() {
        return Math.max(1, getInt("punishments.ban.buffer", 50));
    }

    public String getBanCommand() {
        return getString("punishments.ban.command", "ban %player% Читы [WardlyAC]");
    }

    public String getBanAnimation() {
        return getString("punishments.ban.animation", "meteor").toLowerCase(java.util.Locale.ROOT);
    }

    public double getBanDropRadius() {
        return Math.max(1.0, Math.min(10.0, getDouble("punishments.ban.drop-radius", 4.0)));
    }

    public boolean isBanDropItems() {
        return getBoolean("punishments.ban.drop-items", true);
    }

    public boolean isBanExplode() {
        return getBoolean("punishments.ban.explode", true);
    }

    public boolean isBanBroadcast() {
        return getBoolean("punishments.ban.broadcast", true);
    }

    public String getBanBroadcastMsg() {
        String raw = getString("punishments.ban.broadcast-msg",
                "%prefix%<white>%player%</white> <#FF5555>забанен за читы</#FF5555> <#535452>[<gradient:#C084FC:#6286FF>%check%</gradient><#535452>]");
        String prefix = getString("messages.prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        return raw.replace("%prefix%", prefix);
    }

    public boolean isNotifyOpponentEnabled() {
        return getBoolean("punishments.notify-opponent.enabled", true);
    }

    public String getNotifyOpponentMode() {
        return getString("punishments.notify-opponent.mode", "actionbar").toLowerCase(java.util.Locale.ROOT);
    }

    public long getNotifyOpponentCooldownMs() {
        return Math.max(1L, getInt("punishments.notify-opponent.cooldown-seconds", 3)) * 1000L;
    }

    public String getNotifyOpponentMsg() {
        return getString("punishments.notify-opponent.message",
                "<#535452>[<gradient:#7ED5FF:#6286FF>ᴘᴠᴘ</gradient><#535452>] <#555555>»</#555555> <gray>Противник с читами</gray> <#535452>[<#7ED5FF>урон -%reduce%%<#535452>]");
    }

    public String getNotifyOpponentBoostMsg() {
        return getString("punishments.notify-opponent.message-with-boost",
                "<#535452>[<gradient:#7ED5FF:#6286FF>ᴘᴠᴘ</gradient><#535452>] <#555555>»</#555555> <gray>Противник с читами</gray> <#535452>[<#7ED5FF>он -%reduce%% <#555555>| <#8BA6FF>ты +%boost%%<#535452>]");
    }

    public String getNotifyOpponentOnlyBoostMsg() {
        return getString("punishments.notify-opponent.message-only-boost",
                "<#535452>[<gradient:#7ED5FF:#6286FF>ᴘᴠᴘ</gradient><#535452>] <#555555>»</#555555> <gray>Противник с читами</gray> <#535452>[<#8BA6FF>твой урон +%boost%%<#535452>]");
    }

    public String getMsg(String key, String def) {
        String raw = getString("messages." + key, def);
        String prefix = getString("messages.prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        return raw.replace("%prefix%", prefix);
    }

    @SuppressWarnings("unchecked")
    public List<String> getMsgList(String key, List<String> def) {
        Object val = resolvePath("messages." + key);
        if (val instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        return def;
    }

    private String getString(String path, String def) {
        Object val = resolvePath(path);
        return val != null ? String.valueOf(val) : def;
    }

    private boolean getBoolean(String path, boolean def) {
        Object val = resolvePath(path);
        if (val instanceof Boolean b) return b;
        if (val instanceof String s) return Boolean.parseBoolean(s);
        return def;
    }

    private int getInt(String path, int def) {
        Object val = resolvePath(path);
        if (val instanceof Number n) return n.intValue();
        if (val instanceof String s) {
            try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private double getDouble(String path, double def) {
        Object val = resolvePath(path);
        if (val instanceof Number n) return n.doubleValue();
        if (val instanceof String s) {
            try { return Double.parseDouble(s.trim()); } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    private Object resolvePath(String path) {
        String[] parts = path.split("\\.");
        Object curr = root;
        for (String p : parts) {
            if (!(curr instanceof Map<?, ?> map)) return null;
            curr = map.get(p);
            if (curr == null) return null;
        }
        return curr;
    }

    private static Map<String, Object> defaultConfig() {
        Map<String, Object> root = new LinkedHashMap<>();

        Map<String, Object> cloud = new LinkedHashMap<>();
        cloud.put("license-key", "");
        cloud.put("model", "auto");
        root.put("cloud", cloud);

        Map<String, Object> telemetry = new LinkedHashMap<>();
        telemetry.put("enabled", true);
        root.put("telemetry", telemetry);

        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("prefix", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> ");
        msg.put("ml-alert", "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <gradient:#C084FC:#6286FF>ʟᴀʏᴇʀ 1 · ᴍʟ</gradient> <#555555>»</#555555> <white>%player%</white> <#8BA6FF>провалил</#8BA6FF> <white>%check%</white> <gray>(%prob%%)</gray> <#535452>[%model%<#535452>] (<#FF5555>x%vl%<#535452>)");
        msg.put("model-pro", "<gradient:#FFD166:#F77F00>ᴘʀᴏ</gradient>");
        msg.put("model-flash", "<gradient:#7ED5FF:#6286FF>ꜰʟᴀsʜ</gradient>");
        msg.put("model-test", "<gradient:#4ADE80:#22C55E>ᴛᴇsᴛ</gradient>");
        msg.put("model-legacy", "<gradient:#9CA3AF:#6B7280>ʟᴇɢᴀᴄʏ</gradient>");
        msg.put("status", List.of(
                "<#535452>━━━━━━</#535452> <gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ sᴛᴀᴛᴜs</gradient> <#535452>━━━━━━</#535452>",
                "<gradient:#7ED5FF:#6286FF>ʟᴀʏᴇʀ 0 · ɢʀɪᴍ</gradient> <#555555>»</#555555> <#55FF55>ᴀᴄᴛɪᴠᴇ</#55FF55>",
                "<gradient:#C084FC:#6286FF>ʟᴀʏᴇʀ 1 · ᴍʟ</gradient> <#555555>»</#555555> %ml_status% <#555555>»</#555555> <gray>ᴛᴀʀɪꜰꜰ:</gray> <white>%tariff%</white> <#555555>|</#555555> <gray>ᴍᴏᴅᴇʟ:</gray> %model%",
                "<gray>ᴛʀᴀɪɴ sᴇssɪᴏɴs:</gray> <white>%train_count%</white> <#555555>»</#555555> <gray>ꜰᴀᴋᴇᴘʟᴀʏᴇʀs:</gray> <white>%fake_count%</white>"
        ));
        msg.put("status-connected", "<#55FF55>ᴄᴏɴɴᴇᴄᴛᴇᴅ</#55FF55>");
        msg.put("status-disconnected", "<#FF5555>ᴅɪsᴄᴏɴɴᴇᴄᴛᴇᴅ</#FF5555>");
        msg.put("key-set", "%prefix%<#8BA6FF>Ключ установлен — переподключение к облаку...</#8BA6FF>");
        msg.put("player-not-found", "%prefix%<#FF5555>Игрок не найден:</#FF5555> <white>%player%</white>");
        msg.put("train-started", "%prefix%<#8BA6FF>Запись</#8BA6FF> <#535452>[%mode%<#535452>] для <white>%player%</white> <gray>(только боевые тики)</gray>");
        msg.put("train-stopped", "%prefix%<#8BA6FF>Запись остановлена для</#8BA6FF> <white>%player%</white> <gray>(отправлено %count% тиков)</gray>");
        msg.put("train-no-cloud-stop", "%prefix%<#FF5555>Обучение остановлено, но облако не подключено — %count% тиков не отправлены!</#FF5555>");
        msg.put("no-cloud", "%prefix%<#FF5555>Облако не подключено! Введите /ac key <ключ></#FF5555>");
        msg.put("fakeplayer-spawned", "%prefix%<#8BA6FF>Заспавнен ꜰᴀᴋᴇᴘʟᴀʏᴇʀ</#8BA6FF> <white>%bot%</white> <gray>%mode%</gray>");
        msg.put("fakeplayer-removed", "%prefix%<#8BA6FF>Удалено ꜰᴀᴋᴇᴘʟᴀʏᴇʀ:</#8BA6FF> <white>%count%</white>");
        root.put("messages", msg);

        Map<String, Object> buffer = new LinkedHashMap<>();
        buffer.put("enabled", true);
        buffer.put("decay-amount", 1);
        buffer.put("decay-interval-seconds", 60);
        buffer.put("max-buffer", 50);
        root.put("buffer", buffer);

        Map<String, Object> punishments = new LinkedHashMap<>();
        punishments.put("enabled", true);

        Map<String, Object> dmgReduce = new LinkedHashMap<>();
        dmgReduce.put("enabled", true);
        dmgReduce.put("buffer", 10);
        dmgReduce.put("percent", 40);
        dmgReduce.put("scale-per-buffer", 5);
        dmgReduce.put("max-percent", 80);
        punishments.put("damage-reduce", dmgReduce);

        Map<String, Object> dmgInc = new LinkedHashMap<>();
        dmgInc.put("enabled", true);
        dmgInc.put("buffer", 20);
        dmgInc.put("percent", 30);
        dmgInc.put("scale-per-buffer", 5);
        dmgInc.put("max-percent", 100);
        punishments.put("damage-increase", dmgInc);

        Map<String, Object> lag = new LinkedHashMap<>();
        lag.put("enabled", true);
        lag.put("buffer", 30);
        lag.put("chance", 0.25);
        punishments.put("lag", lag);

        Map<String, Object> ban = new LinkedHashMap<>();
        ban.put("enabled", false);
        ban.put("buffer", 50);
        ban.put("command", "ban %player% Читы [WardlyAC]");
        ban.put("animation", "meteor");
        ban.put("drop-radius", 4.0);
        ban.put("drop-items", true);
        ban.put("explode", true);
        ban.put("broadcast", true);
        ban.put("broadcast-msg", "%prefix%<white>%player%</white> <#FF5555>забанен за читы</#FF5555> <#535452>[<gradient:#C084FC:#6286FF>%check%</gradient><#535452>]");
        punishments.put("ban", ban);

        Map<String, Object> notify = new LinkedHashMap<>();
        notify.put("enabled", true);
        notify.put("mode", "actionbar");
        notify.put("cooldown-seconds", 3);
        notify.put("message", "<#535452>[<gradient:#7ED5FF:#6286FF>ᴘᴠᴘ</gradient><#535452>] <#555555>»</#555555> <gray>Противник с читами</gray> <#535452>[<#7ED5FF>урон -%reduce%%<#535452>]");
        notify.put("message-with-boost", "<#535452>[<gradient:#7ED5FF:#6286FF>ᴘᴠᴘ</gradient><#535452>] <#555555>»</#555555> <gray>Противник с читами</gray> <#535452>[<#7ED5FF>он -%reduce%% <#555555>| <#8BA6FF>ты +%boost%%<#535452>]");
        notify.put("message-only-boost", "<#535452>[<gradient:#7ED5FF:#6286FF>ᴘᴠᴘ</gradient><#535452>] <#555555>»</#555555> <gray>Противник с читами</gray> <#535452>[<#8BA6FF>твой урон +%boost%%<#535452>]");
        punishments.put("notify-opponent", notify);

        root.put("punishments", punishments);

        return root;
    }
}
