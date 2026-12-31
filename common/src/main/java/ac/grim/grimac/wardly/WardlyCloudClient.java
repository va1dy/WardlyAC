package ac.grim.grimac.wardly;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import ac.grim.grimac.utils.anticheat.LogUtil;
import ac.grim.grimac.utils.anticheat.MessageUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;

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

public class WardlyCloudClient {

    private static final int MAX_SEND_QUEUE_SIZE = 2048;
    private static final long VL_DECAY_MS = 10 * 60_000L;
    private static final long PING_INTERVAL_MS = 20_000L;
    private static final long PONG_TIMEOUT_MS = 45_000L;
    private static final long INITIAL_BACKOFF_MS = 2_000L;
    private static final long MAX_BACKOFF_MS = 60_000L;

    private static final class VlEntry {
        int count;
        long lastFlagMs;
    }

    private sealed interface OutgoingFrame permits TextFrame, BinaryFrame {}
    private record TextFrame(String text) implements OutgoingFrame {}
    private record BinaryFrame(ByteBuffer data) implements OutgoingFrame {}

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(6))
            .build();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "WardlyAC-Cloud");
        t.setDaemon(true);
        return t;
    });

    private final Queue<OutgoingFrame> sendQueue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queuedCount = new AtomicInteger(0);
    private final AtomicBoolean sendInFlight = new AtomicBoolean(false);
    private final AtomicBoolean connecting = new AtomicBoolean(false);
    private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);

    private volatile boolean manualClose = false;
    private volatile WebSocket webSocket;
    private volatile ScheduledFuture<?> pingTask;
    private volatile long lastInboundMs = 0L;
    private volatile long currentBackoffMs = INITIAL_BACKOFF_MS;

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

    private final String wsUrl = WardlyConfig.INSTANCE.getWsUrl();
    private volatile String licenseKey = WardlyConfig.INSTANCE.getLicenseKey();
    private volatile String tariffTier = "free";
    private volatile String planTier = "flash";
    private volatile String selectedModel = WardlyConfig.INSTANCE.getSelectedModel();
    private volatile int windowTicks = 40;
    private volatile long sendIntervalMs = 350L;
    private volatile double quotaWeight = 1.0;
    private volatile int telemetryDiscountPercent = 0;
    private volatile boolean supportsExtraModules = false;
    private volatile boolean authenticated = false;
    private volatile boolean canTrain = false;
    private volatile Runnable onCanTrainChanged;
    private volatile String compareModel = "";
    private volatile List<ModelOption> availableModels = List.of();
    private volatile Consumer<String> pendingModelFeedback;

    private final Map<UUID, Map<String, VlEntry>> mlViolations = new ConcurrentHashMap<>();

    public WardlyCloudClient() {}

    public void setLicenseKey(String licenseKey) {
        this.licenseKey = licenseKey == null ? "" : licenseKey.trim();
        WardlyConfig.INSTANCE.setCloudValue("license-key", this.licenseKey);
        updateCanTrain(false);
        reconnect();
    }

    public boolean canTrain() {
        return isAuthenticated() && canTrain;
    }

    public void setOnCanTrainChanged(Runnable callback) {
        this.onCanTrainChanged = callback;
    }

    private void updateCanTrain(boolean next) {
        boolean prev = this.canTrain;
        this.canTrain = next;
        if (next != prev) {
            Runnable cb = this.onCanTrainChanged;
            if (cb != null) cb.run();
        }
    }

    public void sendTelemetryState(boolean enabled) {
        if (!isAuthenticated()) return;
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "set_telemetry");
        payload.addProperty("enabled", enabled);
        enqueueFrame(new TextFrame(payload.toString()));
    }

    public String getWsUrl() {
        return wsUrl;
    }

    public String getLicenseKey() {
        return licenseKey;
    }

    public String getTariffTier() {
        return tariffTier;
    }

    public String getPlanTier() {
        return planTier;
    }

    public String getSelectedModel() {
        return selectedModel;
    }

    public double getQuotaWeight() {
        return quotaWeight;
    }

    public int getTelemetryDiscountPercent() {
        return telemetryDiscountPercent;
    }

    public static String formatQuotaWeight(double w) {
        if (Math.abs(w - Math.rint(w)) < 1e-6) {
            return String.valueOf((int) Math.rint(w));
        }
        return String.format(Locale.US, "%.2f", w).replaceAll("0+$", "").replaceAll("\\.$", "");
    }

    public boolean isProPlan() {
        return supportsExtraModules || "pro".equalsIgnoreCase(planTier) || "test".equalsIgnoreCase(planTier);
    }

    public List<ModelOption> getAvailableModels() {
        return availableModels;
    }

    public List<String> getAvailableModelIds() {
        List<ModelOption> opts = this.availableModels;
        if (opts == null || opts.isEmpty()) {
            return List.of("pro", "flash");
        }
        List<String> ids = new ArrayList<>(opts.size());
        for (ModelOption o : opts) {
            ids.add(o.id());
        }
        return ids;
    }

    public void requestModelSwitch(String model, Consumer<String> feedbackCallback) {
        String norm = (model == null || model.isBlank()) ? "auto" : model.trim().toLowerCase(Locale.ROOT);
        if (!isAuthenticated()) {
            this.selectedModel = norm;
            WardlyConfig.INSTANCE.setSelectedModel(norm);
            if (feedbackCallback != null) {
                feedbackCallback.accept("<#FFAA00>Облако не подключено — модель <white>" + norm.toUpperCase(Locale.ROOT)
                        + "</white> сохранена в wardly.yml и применится при подключении.</#FFAA00>");
            }
            return;
        }
        this.pendingModelFeedback = feedbackCallback;
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "set_model");
        payload.addProperty("model", norm);
        enqueueFrame(new TextFrame(payload.toString()));
    }

    public String getCompareModel() {
        return compareModel;
    }

    public void setCompareModel(String model) {
        String norm = (model == null) ? "" : model.trim().toLowerCase(Locale.ROOT);
        if (norm.equals("off") || norm.equals("none")) {
            norm = "";
        }
        this.compareModel = norm;
        if (isAuthenticated()) {
            JsonObject payload = new JsonObject();
            payload.addProperty("type", "set_compare");
            payload.addProperty("model", norm.isEmpty() ? "off" : norm);
            enqueueFrame(new TextFrame(payload.toString()));
        }
    }

    public int getWindowTicks() {
        return windowTicks;
    }

    public long getSendIntervalMs() {
        return sendIntervalMs;
    }

    public boolean isAuthenticated() {
        return authenticated && webSocket != null;
    }

    public void removePlayer(UUID uuid) {
        if (uuid != null) {
            mlViolations.remove(uuid);
            if (isAuthenticated()) {
                sendCombatResetBinary(uuid, WardlyBinaryProtocol.RESET_DISCONNECT);
            }
        }
    }

    public void connect() {
        if (this.licenseKey == null || this.licenseKey.isBlank()) {
            this.authenticated = false;
            this.manualClose = true;
            LogUtil.warn("[WardlyAC | Слой 1 (ML)] Лицензионный ключ не задан (DISCONNECTED). Зарегистрируйтесь на сайте и введите /ac key <ключ>");
            return;
        }
        manualClose = false;
        if (this.webSocket != null || !connecting.compareAndSet(false, true)) {
            return;
        }
        try {
            authenticated = false;
            URI uri = URI.create(wsUrl);
            httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(6))
                    .buildAsync(uri, new Listener())
                    .whenComplete((ws, err) -> {
                        connecting.set(false);
                        if (err != null || manualClose) {
                            if (ws != null) {
                                try {
                                    ws.sendClose(WebSocket.NORMAL_CLOSURE, "cancelled");
                                } catch (Exception ignored) {
                                }
                            }
                            if (err != null && !manualClose) {
                                LogUtil.warn("[WardlyAC | Слой 1 (ML)] Cloud connect failed: " + err.getMessage());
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
            LogUtil.warn("[WardlyAC | Слой 1 (ML)] Invalid WS URL: " + e.getMessage());
        }
    }

    private void startKeepalive() {
        stopKeepalive();
        pingTask = scheduler.scheduleAtFixedRate(() -> {
            WebSocket ws = this.webSocket;
            if (ws == null || manualClose) return;
            long now = System.currentTimeMillis();
            if (lastInboundMs > 0L && (now - lastInboundMs) > PONG_TIMEOUT_MS) {
                LogUtil.warn("[WardlyAC | Слой 1 (ML)] Cloud keepalive timeout; reconnecting...");
                handleBrokenSocket(ws);
                return;
            }
            try {
                ws.sendPing(ByteBuffer.wrap("ping".getBytes(StandardCharsets.UTF_8)))
                        .whenComplete((ignored, err) -> {
                            if (err != null) {
                                handleBrokenSocket(ws);
                            }
                        });
            } catch (Throwable t) {
                handleBrokenSocket(ws);
            }
        }, PING_INTERVAL_MS, PING_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void stopKeepalive() {
        ScheduledFuture<?> task = pingTask;
        pingTask = null;
        if (task != null) {
            task.cancel(false);
        }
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
            if (!manualClose && this.webSocket == null) {
                connect();
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    public void reconnect() {
        currentBackoffMs = INITIAL_BACKOFF_MS;
        closeSocketOnly();
        connect();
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
        clearSendQueue();
        if (ws != null) {
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "reconnect");
            } catch (Exception ignored) {
            }
        }
    }

    public void close() {
        manualClose = true;
        closeSocketOnly();
        mlViolations.clear();
        scheduler.shutdownNow();
    }

    private void clearSendQueue() {
        sendQueue.clear();
        queuedCount.set(0);
        sendInFlight.set(false);
    }

    /**
     * Thread-safe serialized WebSocket frame sender (supports both binary and text frames).
     * Guarantees strictly one WebSocket send call is in flight across all Netty IO threads.
     */
    private void enqueueFrame(OutgoingFrame frame) {
        if (this.webSocket == null) return;
        if (queuedCount.get() >= MAX_SEND_QUEUE_SIZE) {
            if (sendQueue.poll() != null) {
                queuedCount.decrementAndGet();
            }
        }
        sendQueue.offer(frame);
        queuedCount.incrementAndGet();
        drainSendQueue();
    }

    private void drainSendQueue() {
        if (!sendInFlight.compareAndSet(false, true)) {
            return;
        }
        WebSocket ws = this.webSocket;
        if (ws == null) {
            sendInFlight.set(false);
            return;
        }
        OutgoingFrame next = sendQueue.poll();
        if (next == null) {
            sendInFlight.set(false);
            if (!sendQueue.isEmpty() && this.webSocket != null) {
                drainSendQueue();
            }
            return;
        }
        queuedCount.decrementAndGet();
        try {
            CompletionStage<WebSocket> future;
            if (next instanceof TextFrame tf) {
                future = ws.sendText(tf.text(), true);
            } else {
                future = ws.sendBinary(((BinaryFrame) next).data(), true);
            }
            future.whenComplete((ignored, err) -> {
                sendInFlight.set(false);
                if (err != null) {
                    LogUtil.warn("[WardlyAC | Слой 1 (ML)] WS send failed: " + err.getMessage());
                    handleBrokenSocket(ws);
                    return;
                }
                if (!sendQueue.isEmpty() && this.webSocket == ws) {
                    drainSendQueue();
                }
            });
        } catch (Throwable t) {
            sendInFlight.set(false);
            LogUtil.warn("[WardlyAC | Слой 1 (ML)] WS send exception: " + t.getMessage());
            handleBrokenSocket(ws);
        }
    }

    private void sendAuth() {
        if (this.webSocket == null) return;
        JsonObject payload = new JsonObject();
        payload.addProperty("type", "auth");
        payload.addProperty("key", licenseKey);
        payload.addProperty("telemetry_enabled", WardlyAtlasRecorder.INSTANCE.isTelemetryEnabled());
        String pref = WardlyConfig.INSTANCE.getSelectedModel();
        this.selectedModel = pref;
        if (pref != null && !pref.isBlank() && !"auto".equalsIgnoreCase(pref)) {
            payload.addProperty("model", pref);
        }
        enqueueFrame(new TextFrame(payload.toString()));
    }

    /** Fast binary delta-tick streaming path (43 bytes/tick, stateful server ring-buffer). */
    public void sendCombatTicksBinary(UUID uuid, String playerName, int targetEntityId, List<CombatTick> ticks) {
        if (!isAuthenticated() || ticks.isEmpty()) return;
        ByteBuffer payload = WardlyBinaryProtocol.encodeCombatTicks(uuid, playerName, targetEntityId, ticks);
        enqueueFrame(new BinaryFrame(payload));
    }

    public void sendCombatResetBinary(UUID uuid, byte reason) {
        if (!isAuthenticated() || uuid == null) return;
        enqueueFrame(new BinaryFrame(WardlyBinaryProtocol.encodeCombatReset(uuid, reason)));
    }

    public void sendTrainBatch(String sessionId, String label, String dataset, List<CombatTick> ticks) {
        if (!isAuthenticated() || ticks.isEmpty()) return;

        StringBuilder sb = new StringBuilder(ticks.size() * 180 + 120);
        sb.append("{\"type\":\"train_batch\",\"dataset\":\"").append(escape(dataset))
                .append("\",\"session_id\":\"").append(escape(sessionId))
                .append("\",\"label\":\"").append(escape(label))
                .append("\",\"ticks\":[");
        for (int i = 0; i < ticks.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(ticks.get(i).toJson());
        }
        sb.append("]}");
        enqueueFrame(new TextFrame(sb.toString()));
    }

    public void sendAuraWindow(UUID uuid, String playerName, String kind, List<AuraEvent> events) {
        if (!isAuthenticated() || !isProPlan() || events.isEmpty()) return;

        StringBuilder sb = new StringBuilder(events.size() * 340 + 112);
        sb.append("{\"type\":\"aura_window\",\"kind\":\"").append(escape(kind))
                .append("\",\"uuid\":\"").append(uuid)
                .append("\",\"player\":\"").append(escape(playerName))
                .append("\",\"events\":[");
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).toJson());
        }
        sb.append("]}");
        enqueueFrame(new TextFrame(sb.toString()));
    }

    public void sendAuraTrainBatch(String kind, String sessionId, String label, List<AuraEvent> events) {
        if (!isAuthenticated() || events.isEmpty()) return;

        StringBuilder sb = new StringBuilder(events.size() * 340 + 128);
        sb.append("{\"type\":\"aura_train_batch\",\"kind\":\"").append(escape(kind))
                .append("\",\"session_id\":\"").append(escape(sessionId))
                .append("\",\"label\":\"").append(escape(label))
                .append("\",\"events\":[");
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).toJson());
        }
        sb.append("]}");
        enqueueFrame(new TextFrame(sb.toString()));
    }

    public void sendTriggerWindow(UUID uuid, String playerName, List<TriggerEvent> events) {
        if (!isAuthenticated() || !isProPlan() || events.isEmpty()) return;

        StringBuilder sb = new StringBuilder(events.size() * 200 + 96);
        sb.append("{\"type\":\"trigger_window\",\"uuid\":\"").append(uuid)
                .append("\",\"player\":\"").append(escape(playerName))
                .append("\",\"events\":[");
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).toJson());
        }
        sb.append("]}");
        enqueueFrame(new TextFrame(sb.toString()));
    }

    public void sendTriggerTrainBatch(String sessionId, String label, List<TriggerEvent> events) {
        if (!isAuthenticated() || events.isEmpty()) return;

        StringBuilder sb = new StringBuilder(events.size() * 200 + 112);
        sb.append("{\"type\":\"trigger_train_batch\",\"session_id\":\"").append(escape(sessionId))
                .append("\",\"label\":\"").append(escape(label))
                .append("\",\"events\":[");
        for (int i = 0; i < events.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(events.get(i).toJson());
        }
        sb.append("]}");
        enqueueFrame(new TextFrame(sb.toString()));
    }

    private void handleMessage(String text) {
        JsonObject obj;
        try {
            JsonElement parsed = JsonParser.parseString(text);
            if (!parsed.isJsonObject()) return;
            obj = parsed.getAsJsonObject();
        } catch (Exception e) {
            LogUtil.warn("[WardlyAC | Слой 1 (ML)] Invalid JSON from cloud: " + e.getMessage());
            return;
        }

        String type = getString(obj, "type");
        if (type == null) return;

        switch (type) {
            case "auth_ok" -> {
                this.authenticated = true;
                this.currentBackoffMs = INITIAL_BACKOFF_MS;
                applyPlanAndModelPayload(obj);
                updateCanTrain(getBoolean(obj, "can_train"));
                LogUtil.info("[WardlyAC | Слой 1 (ML)] Connected to Cloud! Tariff=" + tariffTier.toUpperCase(Locale.ROOT)
                        + " Model=" + planTier.toUpperCase(Locale.ROOT)
                        + " (window=" + windowTicks + ", quota=" + formatQuotaWeight(quotaWeight) + "x"
                        + (telemetryDiscountPercent > 0 ? " [-" + telemetryDiscountPercent + "%]" : "")
                        + ", binary-stream=ON)");
                String notice = getString(obj, "model_notice");
                if (notice != null && !notice.isBlank()) {
                    LogUtil.warn("[WardlyAC | Слой 1 (ML)] Model notice: " + notice);
                }
                if (!compareModel.isEmpty()) {
                    JsonObject cmp = new JsonObject();
                    cmp.addProperty("type", "set_compare");
                    cmp.addProperty("model", compareModel);
                    enqueueFrame(new TextFrame(cmp.toString()));
                }
            }
            case "plan_update" -> {
                applyPlanAndModelPayload(obj);
                LogUtil.info("[WardlyAC | Слой 1 (ML)] Active model updated -> " + planTier.toUpperCase(Locale.ROOT)
                        + " (tariff=" + tariffTier.toUpperCase(Locale.ROOT) + ", window=" + windowTicks + ")");
            }
            case "model_ok" -> {
                applyPlanAndModelPayload(obj);
                this.selectedModel = this.planTier;
                WardlyConfig.INSTANCE.setSelectedModel(this.planTier);
                LogUtil.info("[WardlyAC | Слой 1 (ML)] Switched model -> " + planTier.toUpperCase(Locale.ROOT)
                        + " (window=" + windowTicks + ", quota=" + formatQuotaWeight(quotaWeight) + "x)");
                Consumer<String> cb = this.pendingModelFeedback;
                this.pendingModelFeedback = null;
                if (cb != null) {
                    String badge = formatModelBadge(this.planTier);
                    String extras = this.supportsExtraModules ? "<#55FF55>+Trigger/Crystal/Anchor</#55FF55>" : "<gray>только KillAura</gray>";
                    String disc = this.telemetryDiscountPercent > 0 ? " <#55FF55>(-" + this.telemetryDiscountPercent + "% телеметрия)</#55FF55>" : "";
                    cb.accept("<#55FF55>Модель переключена на</#55FF55> " + badge
                            + " <gray>(окно " + windowTicks + "t, квота " + formatQuotaWeight(quotaWeight) + "x" + disc + "<gray>, " + extras + "<gray>)</gray>");
                }
            }
            case "model_error" -> {
                parseAvailableModels(obj);
                String reason = getString(obj, "reason");
                String cur = getString(obj, "current_model");
                if (cur != null && !cur.isBlank()) this.planTier = cur;
                LogUtil.warn("[WardlyAC | Слой 1 (ML)] Model switch rejected: " + reason);
                Consumer<String> cb = this.pendingModelFeedback;
                this.pendingModelFeedback = null;
                if (cb != null) {
                    cb.accept("<#FF5555>Не удалось переключить модель:</#FF5555> <gray>"
                            + (reason != null ? reason : "недоступна для текущего тарифа") + "</gray>");
                }
            }
            case "models_list" -> {
                applyPlanAndModelPayload(obj);
            }
            case "auth_error" -> {
                this.authenticated = false;
                updateCanTrain(false);
                String code = getString(obj, "code");
                String reason = getString(obj, "reason");
                LogUtil.warn("[WardlyAC | Слой 1 (ML)] Auth rejected (" + (code != null ? code : "ERR") + "): " + reason);
                if ("INVALID_KEY".equals(code) || "KEY_REQUIRED".equals(code) || "MAX_SERVERS_EXCEEDED".equals(code)) {
                    this.manualClose = true;
                }
            }
            case "train_error" -> {
                LogUtil.warn("[WardlyAC | Слой 1 (ML)] Train batch rejected: " + getString(obj, "reason"));
            }
            case "verdict" -> {
                boolean flagged = getBoolean(obj, "flagged");
                String cmpModel = getString(obj, "compare_model");
                double cmpProb = getDouble(obj, "compare_probability");
                boolean cmpFlagged = getBoolean(obj, "compare_flagged");

                String player = getString(obj, "player");
                String uuidStr = getString(obj, "uuid");
                String check = getString(obj, "check");
                double prob = getDouble(obj, "probability");
                if (uuidStr == null || player == null) return;

                UUID uuid;
                try {
                    uuid = UUID.fromString(uuidStr);
                } catch (IllegalArgumentException ignored) {
                    return;
                }
                OverheadStatsManager.INSTANCE.recordSample(uuid, prob, flagged);
                WardlyAtlasRecorder.INSTANCE.onVerdict(uuid, player, planTier, prob);
                if (!flagged && !cmpFlagged) return;

                if (flagged) {
                    String resolvedCheck = check != null ? check : "ML.Combat";
                    int vl = incrementVl(uuid, resolvedCheck);
                    int buf = WardlyBufferManager.INSTANCE.addBuffer(uuid, 1, resolvedCheck);
                    notifyFlag(player, resolvedCheck, prob, vl, buf, cmpModel, cmpProb, cmpFlagged);
                    if (WardlyBufferManager.INSTANCE.shouldBan(buf)) {
                        PunishmentService ps = WardlyMLManager.INSTANCE.getPunishmentService();
                        if (ps != null && !ps.isBanning(uuid)) {
                            ps.triggerBan(uuid, player, resolvedCheck);
                        }
                    }
                } else {
                    notifyShadowFlag(player, prob, cmpModel, cmpProb);
                }
            }
            default -> {
            }
        }
    }

    private void applyPlanAndModelPayload(JsonObject obj) {
        if (obj.has("tariff") && obj.get("tariff").isJsonObject()) {
            String t = getString(obj.getAsJsonObject("tariff"), "tier");
            if (t != null && !t.isBlank()) this.tariffTier = t;
        }
        JsonObject planObj = obj.has("plan") && obj.get("plan").isJsonObject()
                ? obj.getAsJsonObject("plan")
                : obj;
        String tier = getString(planObj, "tier");
        if (tier != null && !tier.isBlank()) this.planTier = tier;
        String planTariff = getString(planObj, "tariff");
        if (planTariff != null && !planTariff.isBlank()) this.tariffTier = planTariff;
        Integer win = getInt(planObj, "windowTicks");
        if (win != null && win > 0) this.windowTicks = win;
        Integer interval = getInt(planObj, "sendIntervalMs");
        if (interval != null && interval >= 50) this.sendIntervalMs = interval;
        if (planObj.has("quotaWeight")) {
            double qw = getDouble(planObj, "quotaWeight");
            if (qw > 0.0) this.quotaWeight = qw;
        }
        Integer topDisc = getInt(obj, "telemetry_discount_percent");
        if (topDisc != null && topDisc >= 0) {
            this.telemetryDiscountPercent = topDisc;
        }
        if (planObj.has("supportsExtraModules")) {
            this.supportsExtraModules = getBoolean(planObj, "supportsExtraModules");
        } else {
            this.supportsExtraModules = "pro".equalsIgnoreCase(this.planTier) || "test".equalsIgnoreCase(this.planTier);
        }

        if (obj.has("model") && obj.get("model").isJsonObject()) {
            JsonObject mObj = obj.getAsJsonObject("model");
            String mid = getString(mObj, "id");
            if (mid != null && !mid.isBlank()) this.planTier = mid;
            Integer mWin = getInt(mObj, "windowTicks");
            if (mWin != null && mWin > 0) this.windowTicks = mWin;
            Integer mInt = getInt(mObj, "sendIntervalMs");
            if (mInt != null && mInt >= 50) this.sendIntervalMs = mInt;
            if (mObj.has("quotaWeight")) {
                double mQw = getDouble(mObj, "quotaWeight");
                if (mQw > 0.0) this.quotaWeight = mQw;
            }
            Integer mDisc = getInt(mObj, "telemetryDiscountPercent");
            if (mDisc != null && mDisc >= 0) {
                this.telemetryDiscountPercent = mDisc;
            }
            if (mObj.has("supportsExtraModules")) {
                this.supportsExtraModules = getBoolean(mObj, "supportsExtraModules");
            }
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
            String dn = getString(mo, "displayName");
            String fam = getString(mo, "family");
            String st = getString(mo, "status");
            Integer w = getInt(mo, "windowTicks");
            Integer qw = getInt(mo, "quotaWeight");
            boolean extra = getBoolean(mo, "supportsExtraModules");
            String desc = getString(mo, "description");
            parsed.add(new ModelOption(
                    id,
                    dn != null ? dn : id.toUpperCase(Locale.ROOT),
                    fam != null ? fam : "pro",
                    st != null ? st : "active",
                    w != null ? w : 40,
                    qw != null ? qw : 1,
                    extra,
                    desc != null ? desc : ""
            ));
        }
        this.availableModels = Collections.unmodifiableList(parsed);
    }

    public String formatModelBadge(String tier) {
        String norm = (tier == null || tier.isBlank()) ? "flash" : tier.trim().toLowerCase(Locale.ROOT);
        String customKey = "model-" + norm;
        String fallback = switch (norm) {
            case "pro" -> "<gradient:#FFD166:#F77F00>ᴘʀᴏ</gradient>";
            case "flash" -> "<gradient:#7ED5FF:#6286FF>ꜰʟᴀsʜ</gradient>";
            case "test" -> "<gradient:#4ADE80:#22C55E>ᴛᴇsᴛ</gradient>";
            default -> norm.contains("legacy")
                    ? "<gradient:#9CA3AF:#6B7280>" + norm.toUpperCase(Locale.ROOT) + "</gradient>"
                    : "<gradient:#C084FC:#6286FF>" + norm.toUpperCase(Locale.ROOT) + "</gradient>";
        };
        return WardlyConfig.INSTANCE.getMsg(customKey, fallback);
    }

    private int incrementVl(UUID uuid, String check) {
        long now = System.currentTimeMillis();
        Map<String, VlEntry> perCheck = mlViolations.computeIfAbsent(uuid, k -> new ConcurrentHashMap<>());
        VlEntry entry = perCheck.computeIfAbsent(check, k -> new VlEntry());
        synchronized (entry) {
            if (entry.lastFlagMs > 0L && (now - entry.lastFlagMs) > VL_DECAY_MS) {
                entry.count = 0;
            }
            entry.lastFlagMs = now;
            return ++entry.count;
        }
    }

    private void notifyFlag(String player, String check, double prob, int vl, int buf,
                            String cmpModel, double cmpProb, boolean cmpFlagged) {
        String tierSmall = formatModelBadge(planTier);
        String template = WardlyConfig.INSTANCE.getMsg("ml-alert",
                "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <gradient:#C084FC:#6286FF>ʟᴀʏᴇʀ 1 · ᴍʟ</gradient> <#555555>»</#555555> <white>%player%</white> <#8BA6FF>провалил</#8BA6FF> <white>%check%</white> <gray>(%prob%%)</gray> <#535452>[%model%<#535452>] (<#FF5555>x%vl%<#535452>)");
        String rendered = template
                .replace("%player%", player)
                .replace("%check%", check)
                .replace("%prob%", String.format(Locale.US, "%.1f", prob * 100.0))
                .replace("%model%", tierSmall)
                .replace("%vl%", String.valueOf(vl))
                .replace("%buffer%", String.valueOf(buf));

        if (!template.contains("%buffer%")) {
            rendered += " <#535452>[buf: <#F59E0B>" + buf + "<#535452>]";
        }

        if (cmpModel != null && !cmpModel.isEmpty()) {
            String cmpBadge = formatModelBadge(cmpModel);
            String cmpTag = cmpFlagged ? " <#FF5555>FLAG" : "";
            rendered += String.format(Locale.US, " <#555555>| [%s<#555555>: <gray>%.1f%%%s<#555555>]",
                    cmpBadge, cmpProb * 100.0, cmpTag);
            LogUtil.info(String.format(Locale.US, "[WardlyAC | Слой 1 (ML)] %s failed %s (%.1f%%) [%s] (x%d, buf=%d) | [%s: %.1f%%%s]",
                    player, check, prob * 100.0, planTier.toUpperCase(Locale.ROOT), vl, buf,
                    cmpModel.toUpperCase(Locale.ROOT), cmpProb * 100.0, cmpFlagged ? " FLAG" : ""));
        } else {
            LogUtil.info(String.format(Locale.US, "[WardlyAC | Слой 1 (ML)] %s failed %s (%.1f%%) [%s] (x%d, buf=%d)",
                    player, check, prob * 100.0, planTier.toUpperCase(Locale.ROOT), vl, buf));
        }

        Component msg = MessageUtil.miniMessage(rendered);
        for (PlatformPlayer online : GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()) {
            if (GrimAPI.INSTANCE.getAlertManager().hasAlertsEnabled(online)) {
                online.sendMessage(msg);
            }
        }
    }

    private void notifyShadowFlag(String player, double mainProb, String cmpModel, double cmpProb) {
        if (cmpModel == null || cmpModel.isEmpty()) return;
        String cmpBadge = formatModelBadge(cmpModel);
        String mainBadge = formatModelBadge(planTier);
        String rendered = String.format(
                Locale.US,
                "<gradient:#7ED5FF:#6286FF>ᴡᴀʀᴅʟʏᴀᴄ</gradient> <#555555>»</#555555> <#A78BFA>sʜᴀᴅᴏᴡ</#A78BFA> <#555555>»</#555555> <white>%s</white> <gray>поймала бы</gray> [%s<#555555>] <gray>(%.1f%%)</gray> <#555555>| [%s<#555555>: <gray>%.1f%%<#555555>]",
                player, cmpBadge, cmpProb * 100.0, mainBadge, mainProb * 100.0);

        LogUtil.info(String.format(Locale.US, "[WardlyAC | SHADOW] %s would fail %s (%.1f%%) | [%s: %.1f%%]",
                player, cmpModel.toUpperCase(Locale.ROOT), cmpProb * 100.0, planTier.toUpperCase(Locale.ROOT), mainProb * 100.0));

        Component msg = MessageUtil.miniMessage(rendered);
        for (PlatformPlayer online : GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()) {
            if (GrimAPI.INSTANCE.getAlertManager().hasAlertsEnabled(online)) {
                online.sendMessage(msg);
            }
        }
    }

    private static String escape(String s) {
        if (s == null) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    private static String getString(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        return (el != null && el.isJsonPrimitive()) ? el.getAsString() : null;
    }

    private static Integer getInt(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            return el.getAsInt();
        } catch (Exception ignored) {
            return null;
        }
    }

    private static double getDouble(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return 0.0;
        try {
            return el.getAsDouble();
        } catch (Exception ignored) {
            return 0.0;
        }
    }

    private static boolean getBoolean(JsonObject obj, String key) {
        JsonElement el = obj.get(key);
        if (el == null || !el.isJsonPrimitive()) return false;
        try {
            return el.getAsBoolean();
        } catch (Exception ignored) {
            return false;
        }
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            if (WardlyCloudClient.this.webSocket == null) {
                WardlyCloudClient.this.webSocket = webSocket;
            }
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            if (WardlyCloudClient.this.webSocket != null && webSocket != WardlyCloudClient.this.webSocket) {
                return null;
            }
            lastInboundMs = System.currentTimeMillis();
            buffer.append(data);
            if (last) {
                String full = buffer.toString();
                buffer.setLength(0);
                handleMessage(full);
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            if (WardlyCloudClient.this.webSocket != null && webSocket != WardlyCloudClient.this.webSocket) {
                return null;
            }
            lastInboundMs = System.currentTimeMillis();
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            if (WardlyCloudClient.this.webSocket != null && webSocket != WardlyCloudClient.this.webSocket) {
                return null;
            }
            lastInboundMs = System.currentTimeMillis();
            webSocket.request(1);
            return webSocket.sendPong(message);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (webSocket != WardlyCloudClient.this.webSocket) return;
            LogUtil.warn("[WardlyAC | Слой 1 (ML)] WebSocket error: " + error.getMessage());
            handleBrokenSocket(webSocket);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (webSocket != WardlyCloudClient.this.webSocket) return null;
            handleBrokenSocket(webSocket);
            return null;
        }
    }
}
