package ac.wardly.ml;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

public final class WardlyCloudClient {

    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final int MAX_SEND_QUEUE_SIZE = 2048;
    private static final long VL_DECAY_MS = 10 * 60_000L;
    private static final long PING_INTERVAL_MS = 20_000L;
    private static final long PONG_TIMEOUT_MS = 45_000L;
    private static final long INITIAL_BACKOFF_MS = 2_000L;
    private static final long MAX_BACKOFF_MS = 60_000L;

    public record ModelOption(
            String id,
            String displayName,
            String family,
            String status,
            int windowTicks,
            int quotaWeight,
            boolean supportsExtraModules,
            String description
    ) {}

    private static final class VlEntry {
        int count;
        long lastFlagMs;
    }

    private sealed interface OutgoingFrame permits TextFrame, BinaryFrame {}
    private record TextFrame(String text) implements OutgoingFrame {}
    private record BinaryFrame(ByteBuffer data) implements OutgoingFrame {}

    private final WardlyMlPlugin plugin;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "WardlyAC-ML-Cloud");
        t.setDaemon(true);
        return t;
    });
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .executor(Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "WardlyAC-ML-HTTP");
                t.setDaemon(true);
                return t;
            }))
            .build();

    private final Queue<OutgoingFrame> sendQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedCount = new AtomicInteger(0);
    private final AtomicBoolean sendInFlight = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);

    private final Set<UUID> alertsDisabled = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Map<String, VlEntry>> mlViolations = new ConcurrentHashMap<>();

    private volatile boolean manualClose = false;
    private volatile WebSocket webSocket;
    private volatile ScheduledFuture<?> pingTask;
    private volatile long lastInboundMs = 0L;
    private volatile long currentBackoffMs = INITIAL_BACKOFF_MS;

    private final String wsUrl = WardlyConfig.INSTANCE.getWsUrl();
    private volatile String licenseKey = WardlyConfig.INSTANCE.getLicenseKey();
    private volatile String tariffTier = "free";
    private volatile String planTier = "flash";
    private volatile String selectedModel = WardlyConfig.INSTANCE.getSelectedModel();
    private volatile int windowTicks = 40;
    private volatile double quotaWeight = 1.0;
    private volatile int telemetryDiscountPercent = 0;
    private volatile boolean supportsExtraModules = false;
    private volatile boolean authenticated = false;
    private volatile String compareModel = "";
    private volatile List<ModelOption> availableModels = List.of();
    private volatile Consumer<String> pendingModelFeedback;

    public WardlyCloudClient(WardlyMlPlugin plugin) {
        this.plugin = plugin;
    }

    public static Component mm(String raw) {
        return MM.deserialize(raw);
    }

    public static String formatQuotaWeight(double w) {
        if (Math.abs(w - Math.rint(w)) < 1e-6) return String.valueOf((int) Math.rint(w));
        return String.format(Locale.US, "%.2f", w).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    public boolean toggleAlerts(UUID uuid) {
        if (alertsDisabled.remove(uuid)) return true;
        alertsDisabled.add(uuid);
        return false;
    }

    public boolean hasAlertsEnabled(Player p) {
        return (p.hasPermission("wardlyac.alerts") || p.hasPermission("grim.alerts")) && !alertsDisabled.contains(p.getUniqueId());
    }

    public void setLicenseKey(String key) {
        this.licenseKey = key == null ? "" : key.trim();
        WardlyConfig.INSTANCE.setCloudValue("license-key", this.licenseKey);
        reconnect();
    }

    public String getLicenseKey() { return licenseKey; }
    public String getTariffTier() { return tariffTier; }
    public String getPlanTier() { return planTier; }
    public int getWindowTicks() { return windowTicks; }
    public double getQuotaWeight() { return quotaWeight; }
    public int getTelemetryDiscountPercent() { return telemetryDiscountPercent; }
    public boolean isAuthenticated() { return authenticated && webSocket != null; }
    public List<ModelOption> getAvailableModels() { return availableModels; }

    public List<String> getAvailableModelIds() {
        List<ModelOption> opts = this.availableModels;
        if (opts == null || opts.isEmpty()) return List.of("pro", "flash");
        List<String> ids = new ArrayList<>(opts.size());
        for (ModelOption o : opts) ids.add(o.id());
        return ids;
    }

    public void sendTelemetryState(boolean enabled) {
        if (!isAuthenticated()) return;
        JsonObject p = new JsonObject();
        p.addProperty("type", "set_telemetry");
        p.addProperty("enabled", enabled);
        enqueueFrame(new TextFrame(p.toString()));
    }

    public void setCompareModel(String model) {
        String norm = (model == null) ? "" : model.trim().toLowerCase(Locale.ROOT);
        if (norm.equals("off") || norm.equals("none")) norm = "";
        this.compareModel = norm;
        if (isAuthenticated()) {
            JsonObject p = new JsonObject();
            p.addProperty("type", "set_compare");
            p.addProperty("model", norm.isEmpty() ? "off" : norm);
            enqueueFrame(new TextFrame(p.toString()));
        }
    }

    public void requestModelSwitch(String model, Consumer<String> cb) {
        String norm = (model == null || model.isBlank()) ? "auto" : model.trim().toLowerCase(Locale.ROOT);
        if (!isAuthenticated()) {
            this.selectedModel = norm;
            WardlyConfig.INSTANCE.setSelectedModel(norm);
            if (cb != null) cb.accept("<#FFAA00>Облако не подключено — модель <white>" + norm.toUpperCase(Locale.ROOT) + "</white> сохранена в wardly.yml.</#FFAA00>");
            return;
        }
        this.pendingModelFeedback = cb;
        JsonObject p = new JsonObject();
        p.addProperty("type", "set_model");
        p.addProperty("model", norm);
        enqueueFrame(new TextFrame(p.toString()));
    }

    public void removePlayer(UUID uuid) {
        if (uuid != null) {
            mlViolations.remove(uuid);
            alertsDisabled.remove(uuid);
            if (isAuthenticated()) sendCombatResetBinary(uuid, WardlyBinaryProtocol.RESET_DISCONNECT);
        }
    }

    public void connect() {
        if (this.licenseKey == null || this.licenseKey.isBlank()) {
            this.authenticated = false;
            this.manualClose = true;
            plugin.getLogger().warning("[WardlyAC] Лицензионный ключ не задан. Введите /ac key <ключ>");
            return;
        }
        manualClose = false;
        if (this.webSocket != null || !connecting.compareAndSet(false, true)) return;
        try {
            authenticated = false;
            httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(6))
                    .buildAsync(URI.create(wsUrl), new Listener())
                    .whenComplete((ws, err) -> {
                        connecting.set(false);
                        if (err != null || manualClose) {
                            if (ws != null) {
                                try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "cancelled"); } catch (Exception ignored) {}
                            }
                            if (err != null && !manualClose) {
                                plugin.getLogger().warning("[WardlyAC] Cloud connect failed: " + err.getMessage());
                                scheduleReconnect();
                            }
                            return;
                        }
                        this.webSocket = ws;
                        this.lastInboundMs = System.currentTimeMillis();
                        startKeepalive();
                        sendAuth();
                    });
        } catch (Exception e) {
            connecting.set(false);
            plugin.getLogger().warning("[WardlyAC] Invalid WS URL: " + e.getMessage());
        }
    }

    public void reconnect() {
        currentBackoffMs = INITIAL_BACKOFF_MS;
        closeSocketOnly();
        connect();
    }

    public void close() {
        manualClose = true;
        closeSocketOnly();
        mlViolations.clear();
        scheduler.shutdownNow();
    }

    private void startKeepalive() {
        stopKeepalive();
        pingTask = scheduler.scheduleAtFixedRate(() -> {
            WebSocket ws = this.webSocket;
            if (ws == null || manualClose) return;
            if (lastInboundMs > 0L && (System.currentTimeMillis() - lastInboundMs) > PONG_TIMEOUT_MS) {
                handleBrokenSocket(ws);
                return;
            }
            try {
                ws.sendPing(ByteBuffer.wrap("ping".getBytes(StandardCharsets.UTF_8)))
                        .whenComplete((ignored, err) -> { if (err != null) handleBrokenSocket(ws); });
            } catch (Throwable t) {
                handleBrokenSocket(ws);
            }
        }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopKeepalive() {
        ScheduledFuture<?> task = pingTask;
        pingTask = null;
        if (task != null) task.cancel(false);
    }

    private void scheduleReconnect() {
        if (manualClose || scheduler.isShutdown()) return;
        if (!reconnectScheduled.compareAndSet(false, true)) return;
        long base = currentBackoffMs;
        long jitter = ThreadLocalRandom.current().nextLong(-base / 5, base / 5 + 1);
        long delayMs = Math.max(1000L, base + jitter);
        currentBackoffMs = Math.min(MAX_BACKOFF_MS, base * 2L);
        scheduler.schedule(() -> {
            reconnectScheduled.set(false);
            if (!manualClose && this.webSocket == null) connect();
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    private void handleBrokenSocket(WebSocket broken) {
        if (broken == null || broken != this.webSocket) return;
        closeSocketOnly();
        scheduleReconnect();
    }

    private void closeSocketOnly() {
        authenticated = false;
        stopKeepalive();
        WebSocket ws = this.webSocket;
        this.webSocket = null;
        sendQueue.clear();
        queuedCount.set(0);
        sendInFlight.set(false);
        if (ws != null) {
            try { ws.sendClose(WebSocket.NORMAL_CLOSURE, "reconnect"); } catch (Exception ignored) {}
        }
    }

    private void enqueueFrame(OutgoingFrame frame) {
        if (this.webSocket == null) return;
        if (queuedCount.get() >= MAX_SEND_QUEUE_SIZE && sendQueue.poll() != null) queuedCount.decrementAndGet();
        sendQueue.offer(frame);
        queuedCount.incrementAndGet();
        drainSendQueue();
    }

    private void drainSendQueue() {
        if (!sendInFlight.compareAndSet(false, true)) return;
        WebSocket ws = this.webSocket;
        if (ws == null) { sendInFlight.set(false); return; }
        OutgoingFrame next = sendQueue.poll();
        if (next == null) {
            sendInFlight.set(false);
            if (!sendQueue.isEmpty() && this.webSocket != null) drainSendQueue();
            return;
        }
        queuedCount.decrementAndGet();
        try {
            CompletionStage<WebSocket> fut = (next instanceof TextFrame tf)
                    ? ws.sendText(tf.text(), true)
                    : ws.sendBinary(((BinaryFrame) next).data(), true);
            fut.whenComplete((ignored, err) -> {
                sendInFlight.set(false);
                if (err != null) { handleBrokenSocket(ws); return; }
                if (!sendQueue.isEmpty() && this.webSocket == ws) drainSendQueue();
            });
        } catch (Throwable t) {
            sendInFlight.set(false);
            handleBrokenSocket(ws);
        }
    }

    private void sendAuth() {
        if (this.webSocket == null) return;
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "auth");
        payload.addProperty("key", licenseKey);
        payload.addProperty("telemetry_enabled", WardlyConfig.INSTANCE.isTelemetryEnabled());
        String pref = WardlyConfig.INSTANCE.getSelectedModel();
        this.selectedModel = pref;
        if (pref != null && !pref.isBlank() && !"auto".equalsIgnoreCase(pref)) {
            payload.addProperty("model", pref);
        }
        enqueueFrame(new TextFrame(payload.toString()));
    }

    public void sendCombatTicksBinary(UUID uuid, String playerName, int targetEntityId, List<CombatTick> ticks) {
        if (!isAuthenticated() || ticks.isEmpty()) return;
        enqueueFrame(new BinaryFrame(WardlyBinaryProtocol.encodeCombatTicks(uuid, playerName, targetEntityId, ticks)));
    }

    public void sendCombatResetBinary(UUID uuid, byte reason) {
        if (!isAuthenticated() || uuid == null) return;
        enqueueFrame(new BinaryFrame(WardlyBinaryProtocol.encodeCombatReset(uuid, reason)));
    }

    private void handleMessage(String text) {
        JsonObject obj;
        try {
            JsonElement parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject()) return;
            obj = parsed.getAsJsonObject();
        } catch (Exception ignored) {
            return;
        }
        String type = getString(obj, "type");
        if (type == null) return;

        switch (type) {
            case "auth_ok" -> {
                this.authenticated = true;
                this.currentBackoffMs = INITIAL_BACKOFF_MS;
                applyPayload(obj);
                plugin.getLogger().info("[WardlyAC | Pure ML] Connected! Tariff=" + tariffTier.toUpperCase(Locale.ROOT)
                        + " Model=" + planTier.toUpperCase(Locale.ROOT) + " (quota=" + formatQuotaWeight(quotaWeight) + "x)");
                if (!compareModel.isEmpty()) {
                    JsonObject cmp = new JsonObject();
                    cmp.addProperty("type", "set_compare");
                    cmp.addProperty("model", compareModel);
                    enqueueFrame(new TextFrame(cmp.toString()));
                }
            }
            case "plan_update" -> {
                applyPayload(obj);
                plugin.getLogger().info("[WardlyAC | Pure ML] Active model updated -> " + planTier.toUpperCase(Locale.ROOT));
            }
            case "model_ok" -> {
                applyPayload(obj);
                this.selectedModel = this.planTier;
                WardlyConfig.INSTANCE.setSelectedModel(this.planTier);
                Consumer<String> cb = this.pendingModelFeedback;
                this.pendingModelFeedback = null;
                if (cb != null) {
                    String badge = formatModelBadge(this.planTier);
                    String disc = this.telemetryDiscountPercent > 0 ? " <#55FF55>(-" + this.telemetryDiscountPercent + "% телеметрия)</#55FF55>" : "";
                    cb.accept("<#55FF55>Модель переключена на</#55FF55> " + badge + " <gray>(квота " + formatQuotaWeight(quotaWeight) + "x" + disc + "<gray>)</gray>");
                }
            }
            case "model_error" -> {
                parseAvailableModels(obj);
                String reason = getString(obj, "reason");
                Consumer<String> cb = this.pendingModelFeedback;
                this.pendingModelFeedback = null;
                if (cb != null) cb.accept("<#FF5555>Не удалось переключить модель:</#FF5555> <gray>" + (reason != null ? reason : "недоступно") + "</gray>");
            }
            case "auth_error" -> {
                this.authenticated = false;
                String code = getString(obj, "code");
                plugin.getLogger().warning("[WardlyAC | Pure ML] Auth rejected (" + code + "): " + getString(obj, "reason"));
                if ("INVALID_KEY".equals(code) || "KEY_REQUIRED".equals(code) || "MAX_SERVERS_EXCEEDED".equals(code)) this.manualClose = true;
            }
            case "verdict" -> {
                boolean flagged = getBoolean(obj, "flagged");
                String cmpModel = getString(obj, "compare_model");
                double cmpProb = getDouble(obj, "compare_probability");
                boolean cmpFlagged = getBoolean(obj, "compare_flagged");
                if (!flagged && !cmpFlagged) return;
                String player = getString(obj, "player");
                String uuidStr = getString(obj, "uuid");
                String check = getString(obj, "check");
                double prob = getDouble(obj, "probability");
                if (uuidStr == null || player == null) return;
                UUID uuid;
                try { uuid = UUID.fromString(uuidStr); } catch (IllegalArgumentException ignored) { return; }

                if (flagged) {
                    String resolvedCheck = check != null ? check : "ML.Combat";
                    int vl = incrementVl(uuid, resolvedCheck);
                    int buf = WardlyBufferManager.INSTANCE.addBuffer(uuid, 1, resolvedCheck);
                    notifyFlag(player, resolvedCheck, prob, vl, buf, cmpModel, cmpProb, cmpFlagged);
                    if (WardlyBufferManager.INSTANCE.shouldBan(buf)) {
                        WardlyPunishmentService ps = plugin.getPunishmentService();
                        if (ps != null && !ps.isBanning(uuid)) ps.triggerBan(uuid, player, resolvedCheck);
                    }
                } else {
                    notifyShadowFlag(player, prob, cmpModel, cmpProb);
                }
            }
            default -> {}
        }
    }

    private void applyPayload(JsonObject obj) {
        if (obj.has("tariff") && obj.get("tariff").isJsonObject()) {
            String t = getString(obj.getAsJsonObject("tariff"), "tier");
            if (t != null && !t.isBlank()) this.tariffTier = t;
        }
        JsonObject planObj = obj.has("plan") && obj.get("plan").isJsonObject() ? obj.getAsJsonObject("plan") : obj;
        String tier = getString(planObj, "tier");
        if (tier != null && !tier.isBlank()) this.planTier = tier;
        Integer win = getInt(planObj, "windowTicks");
        if (win != null && win > 0) this.windowTicks = win;
        if (planObj.has("quotaWeight")) {
            double qw = getDouble(planObj, "quotaWeight");
            if (qw > 0.0) this.quotaWeight = qw;
        }
        Integer topDisc = getInt(obj, "telemetry_discount_percent");
        if (topDisc != null && topDisc >= 0) this.telemetryDiscountPercent = topDisc;
        if (obj.has("model") && obj.get("model").isJsonObject()) {
            JsonObject mObj = obj.getAsJsonObject("model");
            String mid = getString(mObj, "id");
            if (mid != null && !mid.isBlank()) this.planTier = mid;
            if (mObj.has("quotaWeight")) {
                double mq = getDouble(mObj, "quotaWeight");
                if (mq > 0.0) this.quotaWeight = mq;
            }
            Integer md = getInt(mObj, "telemetryDiscountPercent");
            if (md != null && md >= 0) this.telemetryDiscountPercent = md;
            if (mObj.has("supportsExtraModules")) this.supportsExtraModules = getBoolean(mObj, "supportsExtraModules");
        }
        parseAvailableModels(obj);
    }

    private void parseAvailableModels(JsonObject obj) {
        if (!obj.has("available_models") || !obj.get("available_models").isJsonArray()) return;
        JsonArray arr = obj.getAsJsonArray("available_models");
        List<ModelOption> parsed = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject mo = el.getAsJsonObject();
            String id = getString(mo, "id");
            if (id == null || id.isBlank()) continue;
            parsed.add(new ModelOption(
                    id,
                    getString(mo, "displayName") != null ? getString(mo, "displayName") : id.toUpperCase(Locale.ROOT),
                    getString(mo, "family") != null ? getString(mo, "family") : "pro",
                    getString(mo, "status") != null ? getString(mo, "status") : "active",
                    getInt(mo, "windowTicks") != null ? getInt(mo, "windowTicks") : 40,
                    getInt(mo, "quotaWeight") != null ? getInt(mo, "quotaWeight") : 1,
                    getBoolean(mo, "supportsExtraModules"),
                    getString(mo, "description") != null ? getString(mo, "description") : ""
            ));
        }
        this.availableModels = Collections.unmodifiableList(parsed);
    }

    public String formatModelBadge(String tier) {
        String norm = (tier == null || tier.isBlank()) ? "flash" : tier.trim().toLowerCase(Locale.ROOT);
        String fallback = switch (norm) {
            case "pro" -> "<gradient:#FFD166:#F77F00>ᴘʀᴏ</gradient>";
            case "flash" -> "<gradient:#7ED5FF:#6286FF>ꜰʟᴀsʜ</gradient>";
            case "test" -> "<gradient:#4ADE80:#22C55E>ᴛᴇsᴛ</gradient>";
            default -> norm.contains("legacy")
                    ? "<gradient:#9CA3AF:#6B7280>" + norm.toUpperCase(Locale.ROOT) + "</gradient>"
                    : "<gradient:#C084FC:#6286FF>" + norm.toUpperCase(Locale.ROOT) + "</gradient>";
        };
        return WardlyConfig.INSTANCE.getMsg("model-" + norm, fallback);
    }

    private int incrementVl(UUID uuid, String check) {
        long now = System.currentTimeMillis();
        VlEntry entry = mlViolations.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(check, k -> new VlEntry());
        synchronized (entry) {
            if (entry.lastFlagMs > 0L && (now - entry.lastFlagMs) > VL_DECAY_MS) entry.count = 0;
            entry.lastFlagMs = now;
            return ++entry.count;
        }
    }

    private void notifyFlag(String player, String check, double prob, int vl, int buf,
                            String cmpModel, double cmpProb, boolean cmpFlagged) {
        String badge = formatModelBadge(planTier);
        String rendered = String.format(Locale.US,
                "%s<gradient:#C084FC:#6286FF>ᴍʟ</gradient> <#555555>»</#555555> <white>%s</white> <#8BA6FF>провалил</#8BA6FF> <white>%s</white> <gray>(%.1f%%)</gray> <#535452>[%s<#535452>] (<#FF5555>x%d<#535452>) <#535452>[buf: <#F59E0B>%d<#535452>]",
                WardlyConfig.INSTANCE.getPrefix(), player, check, prob * 100.0, badge, vl, buf);
        if (cmpModel != null && !cmpModel.isEmpty()) {
            rendered += String.format(Locale.US, " <#555555>| [%s<#555555>: <gray>%.1f%%%s<#555555>]",
                    formatModelBadge(cmpModel), cmpProb * 100.0, cmpFlagged ? " <#FF5555>FLAG" : "");
        }
        Component comp = mm(rendered);
        plugin.getLogger().info(String.format(Locale.US, "[WardlyAC | ML] %s failed %s (%.1f%%) [%s] (x%d, buf=%d)",
                player, check, prob * 100.0, planTier.toUpperCase(Locale.ROOT), vl, buf));
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (hasAlertsEnabled(online)) online.sendMessage(comp);
            }
        });
    }

    private void notifyShadowFlag(String player, double mainProb, String cmpModel, double cmpProb) {
        if (cmpModel == null || cmpModel.isEmpty()) return;
        Component comp = mm(String.format(Locale.US,
                "%s<#A78BFA>sʜᴀᴅᴏᴡ</#A78BFA> <#555555>»</#555555> <white>%s</white> <gray>поймала бы</gray> [%s<#555555>] <gray>(%.1f%%)</gray> <#555555>| [%s<#555555>: <gray>%.1f%%<#555555>]",
                WardlyConfig.INSTANCE.getPrefix(), player, formatModelBadge(cmpModel), cmpProb * 100.0, formatModelBadge(planTier), mainProb * 100.0));
        Bukkit.getScheduler().runTask(plugin, () -> {
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (hasAlertsEnabled(online)) online.sendMessage(comp);
            }
        });
    }

    private static String getString(JsonObject o, String k) {
        JsonElement e = o.get(k); return (e != null && e.isJsonPrimitive()) ? e.getAsString() : null;
    }
    private static Integer getInt(JsonObject o, String k) {
        JsonElement e = o.get(k); if (e == null || !e.isJsonPrimitive()) return null;
        try { return e.getAsInt(); } catch (Exception ignored) { return null; }
    }
    private static double getDouble(JsonObject o, String k) {
        JsonElement e = o.get(k); if (e == null || !e.isJsonPrimitive()) return 0.0;
        try { return e.getAsDouble(); } catch (Exception ignored) { return 0.0; }
    }
    private static boolean getBoolean(JsonObject o, String k) {
        JsonElement e = o.get(k); if (e == null || !e.isJsonPrimitive()) return false;
        try { return e.getAsBoolean(); } catch (Exception ignored) { return false; }
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();
        @Override public void onOpen(WebSocket ws) { if (WardlyCloudClient.this.webSocket == null) WardlyCloudClient.this.webSocket = ws; ws.request(1); }
        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (WardlyCloudClient.this.webSocket != null && ws != WardlyCloudClient.this.webSocket) return null;
            lastInboundMs = System.currentTimeMillis();
            buffer.append(data);
            if (last) { String full = buffer.toString(); buffer.setLength(0); handleMessage(full); }
            ws.request(1);
            return null;
        }
        @Override public CompletionStage<?> onPong(WebSocket ws, ByteBuffer msg) { lastInboundMs = System.currentTimeMillis(); ws.request(1); return null; }
        @Override public CompletionStage<?> onPing(WebSocket ws, ByteBuffer msg) { lastInboundMs = System.currentTimeMillis(); ws.request(1); return ws.sendPong(msg); }
        @Override public void onError(WebSocket ws, Throwable err) { if (ws == WardlyCloudClient.this.webSocket) handleBrokenSocket(ws); }
        @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) { if (ws == WardlyCloudClient.this.webSocket) handleBrokenSocket(ws); return null; }
    }
}
