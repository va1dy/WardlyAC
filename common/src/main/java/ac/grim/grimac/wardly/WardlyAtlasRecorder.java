package ac.grim.grimac.wardly;

import ac.grim.grimac.utils.anticheat.LogUtil;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.GZIPOutputStream;

/**
 * Lightweight ring-buffer combat recorder for WardlyAC Atlas.
 * Keeps the last ~5s (100 ticks) in RAM per player and only uploads when
 * the gateway reports ac_prob >= 0.20 (with 3s post-roll and 30s cooldown).
 * Supports content-addressed chunk deduplication via `/api/atlas/chunks/check`.
 */
public final class WardlyAtlasRecorder {

    public static final WardlyAtlasRecorder INSTANCE = new WardlyAtlasRecorder();

    public record ChunkPayload(int cx, int cz, String hash, byte[] compressedBytes) {}
    public record WorldCapture(String worldName, List<ChunkPayload> chunks) {}
    public record ActorEquipment(
            String mainHand,
            String offHand,
            String boots,
            String leggings,
            String chestplate,
            String helmet
    ) {
        public JsonArray toJsonArray() {
            JsonArray arr = new JsonArray(6);
            addSlot(arr, mainHand);
            addSlot(arr, offHand);
            addSlot(arr, boots);
            addSlot(arr, leggings);
            addSlot(arr, chestplate);
            addSlot(arr, helmet);
            return arr;
        }

        private static void addSlot(JsonArray arr, String itemKey) {
            if (itemKey == null || itemKey.isEmpty()) arr.add((String) null);
            else arr.add(itemKey);
        }
    }

    @FunctionalInterface
    public interface ChunkProvider {
        WorldCapture capture(UUID playerUuid, double x, double y, double z, int radius);

        default ActorEquipment captureEquipment(UUID playerUuid) {
            return null;
        }

        default String getServerVersion() {
            return "1.21.11";
        }
    }

    private static final int PRE_ROLL_TICKS = 100;
    private static final int POST_ROLL_TICKS = 100;       // 5s tail after prob drops < 20%
    private static final int MAX_RECORDED_TICKS = 7200;   // 6 min safety cap (dynamic duration while prob >= 20%)
    private static final long IDLE_FLUSH_MS = 8_000L;     // flush open clip if combat stops for 8s
    private static final int CHUNK_RADIUS = 2;
    private static final int MAX_CHUNK_ANCHORS = 4;       // cover moving chases without blowing up payload
    private static final int MAX_KNOWN_HASHES = 4096;
    private static final double TRIGGER_THRESHOLD = 0.20;
    private static final long UPLOAD_COOLDOWN_MS = 10_000L;
    private static final long PVP_RECENCY_MS = 3_000L;

    private static final int FLAG_SWING = 1 << 0;
    private static final int FLAG_HURT = 1 << 1;
    private static final int FLAG_ON_GROUND = 1 << 4;

    private static final int EQUIP_REFRESH_INTERVAL_MS = 500;

    private record TickFrame(
            double px, double py, double pz, float yaw, float pitch,
            double tx, double ty, double tz, float tYaw, float tPitch,
            int pFlags, int tFlags, int pingMs, float acProb,
            String targetName,
            ActorEquipment pEquip,
            ActorEquipment tEquip
    ) {}

    private static final class ActiveCapture {
        final UUID playerUuid;
        final String playerName;
        final String modelName;
        final List<TickFrame> frames;
        volatile UUID lastTargetUuid;
        volatile long lastFrameAtMs;
        float acPeak;
        int remainingPostTicks = POST_ROLL_TICKS;

        ActiveCapture(UUID playerUuid, String playerName, String modelName, List<TickFrame> seed, float acPeak, UUID lastTargetUuid) {
            this.playerUuid = playerUuid;
            this.playerName = playerName;
            this.modelName = modelName;
            this.frames = seed;
            this.acPeak = acPeak;
            this.lastTargetUuid = lastTargetUuid;
            this.lastFrameAtMs = System.currentTimeMillis();
        }
    }

    private final Map<UUID, Deque<TickFrame>> ringBuffers = new ConcurrentHashMap<>();
    private final Map<UUID, Float> lastProb = new ConcurrentHashMap<>();
    private final Map<UUID, ActiveCapture> activeCaptures = new ConcurrentHashMap<>();
    private final Map<UUID, Long> cooldownUntilMs = new ConcurrentHashMap<>();
    private final Map<UUID, ActorEquipment> cachedEquipment = new ConcurrentHashMap<>();
    private final Map<UUID, Long> equipRefreshMs = new ConcurrentHashMap<>();
    private final Map<UUID, UUID> lastTargetByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Long> lastPvpTickMs = new ConcurrentHashMap<>();
    private final Set<String> knownUploadedHashes = ConcurrentHashMap.newKeySet();
    private volatile ChunkProvider chunkProvider;
    private volatile boolean telemetryEnabled = WardlyConfig.INSTANCE.isTelemetryEnabled();
    private final AtomicLong clipsUploaded = new AtomicLong();
    private final AtomicLong chunksUploaded = new AtomicLong();
    private final AtomicLong chunksDeduplicated = new AtomicLong();
    private final AtomicLong bytesUploaded = new AtomicLong();

    public boolean isTelemetryEnabled() {
        return telemetryEnabled;
    }

    public void setTelemetryEnabled(boolean enabled) {
        this.telemetryEnabled = enabled;
        if (!enabled) {
            ringBuffers.clear();
            activeCaptures.clear();
        }
    }

    public long getClipsUploaded() {
        return clipsUploaded.get();
    }

    public long getChunksUploaded() {
        return chunksUploaded.get();
    }

    public long getChunksDeduplicated() {
        return chunksDeduplicated.get();
    }

    public long getBytesUploaded() {
        return bytesUploaded.get();
    }

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private final ScheduledExecutorService uploader = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "WardlyAC-AtlasUploader");
        t.setDaemon(true);
        return t;
    });

    private WardlyAtlasRecorder() {
        uploader.scheduleAtFixedRate(this::flushIdleCaptures, 5, 5, TimeUnit.SECONDS);
    }

    private void flushIdleCaptures() {
        if (activeCaptures.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, ActiveCapture> entry : activeCaptures.entrySet()) {
            ActiveCapture cap = entry.getValue();
            if (now - cap.lastFrameAtMs >= IDLE_FLUSH_MS) {
                if (activeCaptures.remove(entry.getKey(), cap)) {
                    cooldownUntilMs.put(entry.getKey(), now + UPLOAD_COOLDOWN_MS);
                    submitUpload(cap);
                }
            }
        }
    }

    public void setChunkProvider(ChunkProvider chunkProvider) {
        this.chunkProvider = chunkProvider;
    }

    private void scheduleEquipmentRefreshIfNeeded(UUID actorUuid, long nowMs) {
        if (actorUuid == null || chunkProvider == null) return;
        Long nextAllowed = equipRefreshMs.get(actorUuid);
        if (nextAllowed != null && nowMs < nextAllowed) return;
        equipRefreshMs.put(actorUuid, nowMs + EQUIP_REFRESH_INTERVAL_MS);
        ChunkProvider provider = this.chunkProvider;
        uploader.submit(() -> {
            try {
                ActorEquipment eq = provider.captureEquipment(actorUuid);
                if (eq != null) {
                    cachedEquipment.put(actorUuid, eq);
                }
            } catch (Exception ignored) {
            }
        });
    }

    public void recordTick(
            UUID uuid,
            double px, double py, double pz, float yaw, float pitch,
            double tx, double ty, double tz, float tYaw, float tPitch,
            boolean swing, boolean attack, boolean onGround, int pingMs,
            UUID targetUuid, String targetName, boolean targetSwing, boolean targetOnGround
    ) {
        if (!telemetryEnabled || uuid == null || targetUuid == null
                || targetName == null || targetName.isEmpty()) return;
        long nowMs = System.currentTimeMillis();
        lastPvpTickMs.put(uuid, nowMs);
        scheduleEquipmentRefreshIfNeeded(uuid, nowMs);
        lastTargetByPlayer.put(uuid, targetUuid);
        scheduleEquipmentRefreshIfNeeded(targetUuid, nowMs);

        int pFlags = (swing ? FLAG_SWING : 0) | (onGround ? FLAG_ON_GROUND : 0);
        int tFlags = (targetSwing ? FLAG_SWING : 0)
                | (attack ? FLAG_HURT : 0)
                | (targetOnGround ? FLAG_ON_GROUND : 0);
        float prob = lastProb.getOrDefault(uuid, 0.0f);
        ActorEquipment pEquip = cachedEquipment.get(uuid);
        ActorEquipment tEquip = targetUuid != null ? cachedEquipment.get(targetUuid) : null;
        TickFrame frame = new TickFrame(
                px, py, pz, yaw, pitch,
                tx, ty, tz, tYaw, tPitch,
                pFlags, tFlags, Math.max(0, pingMs), prob,
                targetName, pEquip, tEquip
        );

        ActiveCapture cap = activeCaptures.get(uuid);
        if (cap != null) {
            synchronized (cap) {
                if (targetUuid != null) cap.lastTargetUuid = targetUuid;
                cap.lastFrameAtMs = nowMs;
                if (cap.frames.size() < MAX_RECORDED_TICKS) {
                    cap.frames.add(frame);
                }
                if (prob > cap.acPeak) cap.acPeak = prob;
                if (prob >= TRIGGER_THRESHOLD) {
                    cap.remainingPostTicks = POST_ROLL_TICKS;
                } else {
                    cap.remainingPostTicks--;
                }
                if (cap.remainingPostTicks <= 0 || cap.frames.size() >= MAX_RECORDED_TICKS) {
                    if (activeCaptures.remove(uuid, cap)) {
                        cooldownUntilMs.put(uuid, nowMs + UPLOAD_COOLDOWN_MS);
                        submitUpload(cap);
                    }
                }
            }
            return;
        }

        Deque<TickFrame> ring = ringBuffers.computeIfAbsent(uuid, k -> new ArrayDeque<>(PRE_ROLL_TICKS));
        synchronized (ring) {
            ring.addLast(frame);
            while (ring.size() > PRE_ROLL_TICKS) {
                ring.removeFirst();
            }
        }
    }

    public void onVerdict(UUID uuid, String playerName, String modelName, double probability) {
        if (!telemetryEnabled || uuid == null || playerName == null) return;
        float prob = (float) Math.max(0.0, Math.min(1.0, probability));
        lastProb.put(uuid, prob);

        if (prob < TRIGGER_THRESHOLD) return;

        ActiveCapture existing = activeCaptures.get(uuid);
        if (existing != null) {
            synchronized (existing) {
                if (prob > existing.acPeak) existing.acPeak = prob;
                existing.remainingPostTicks = POST_ROLL_TICKS;
            }
            return;
        }

        long now = System.currentTimeMillis();
        Long lastPvp = lastPvpTickMs.get(uuid);
        if (lastPvp == null || now - lastPvp > PVP_RECENCY_MS) return;
        long until = cooldownUntilMs.getOrDefault(uuid, 0L);
        if (now < until) return;

        Deque<TickFrame> ring = ringBuffers.get(uuid);
        if (ring == null) return;
        List<TickFrame> seed;
        synchronized (ring) {
            if (ring.isEmpty()) return;
            seed = new ArrayList<>(ring);
            ring.clear();
        }
        activeCaptures.put(uuid, new ActiveCapture(
                uuid,
                playerName,
                modelName != null ? modelName : "flash",
                seed,
                prob,
                lastTargetByPlayer.get(uuid)
        ));
    }

    public void removePlayer(UUID uuid) {
        if (uuid == null) return;
        ringBuffers.remove(uuid);
        lastProb.remove(uuid);
        cooldownUntilMs.remove(uuid);
        cachedEquipment.remove(uuid);
        equipRefreshMs.remove(uuid);
        lastTargetByPlayer.remove(uuid);
        lastPvpTickMs.remove(uuid);
        ActiveCapture cap = activeCaptures.remove(uuid);
        if (cap != null && !cap.frames.isEmpty()) {
            submitUpload(cap);
        }
    }

    private void submitUpload(ActiveCapture cap) {
        WardlyCloudClient cloud = WardlyMLManager.INSTANCE.getCloudClient();
        String baseUrl = toHttpBase(cloud.getWsUrl());
        String apiKey = cloud.getLicenseKey();
        if (baseUrl == null || apiKey == null || apiKey.isBlank() || cap.frames.isEmpty()) return;

        final ChunkProvider provider = this.chunkProvider;

        // Run chunk capture (dispatched safely to main thread inside provider), compression,
        // and HTTP upload strictly off the Netty packet IO thread!
        uploader.submit(() -> {
            try {
                String worldName = "unknown";
                Map<Long, ChunkPayload> chunkMap = new HashMap<>();
                if (provider != null) {
                    List<TickFrame> anchors = selectChunkAnchors(cap.frames);
                    for (TickFrame anchor : anchors) {
                        try {
                            WorldCapture wc = provider.capture(cap.playerUuid, anchor.px, anchor.py, anchor.pz, CHUNK_RADIUS);
                            if (wc != null) {
                                if (wc.worldName() != null && !wc.worldName().isEmpty()) {
                                    worldName = wc.worldName();
                                }
                                for (ChunkPayload cp : wc.chunks()) {
                                    long key = (((long) cp.cx()) << 32) | (cp.cz() & 0xFFFFFFFFL);
                                    chunkMap.putIfAbsent(key, cp);
                                }
                            }
                        } catch (Exception e) {
                            LogUtil.warn("[WardlyAC | Atlas] Chunk snapshot failed: " + e.getMessage());
                        }
                    }
                }
                List<ChunkPayload> chunks = new ArrayList<>(chunkMap.values());
                uploadMissingChunks(baseUrl, apiKey, chunks);

                JsonArray chunkRefs = new JsonArray();
                for (ChunkPayload cp : chunks) {
                    JsonObject ref = new JsonObject();
                    ref.addProperty("cx", cp.cx());
                    ref.addProperty("cz", cp.cz());
                    ref.addProperty("hash", cp.hash());
                    chunkRefs.add(ref);
                }

                ActorEquipment fallbackPEquip = cachedEquipment.get(cap.playerUuid);
                ActorEquipment fallbackTEquip = cap.lastTargetUuid != null ? cachedEquipment.get(cap.lastTargetUuid) : null;
                if (provider != null) {
                    if (fallbackPEquip == null) {
                        try {
                            fallbackPEquip = provider.captureEquipment(cap.playerUuid);
                        } catch (Exception ignored) {
                        }
                    }
                    if (fallbackTEquip == null && cap.lastTargetUuid != null) {
                        try {
                            fallbackTEquip = provider.captureEquipment(cap.lastTargetUuid);
                        } catch (Exception ignored) {
                        }
                    }
                }

                JsonObject clipJson = buildReplayClipJson(cap, worldName, chunkRefs, fallbackPEquip, fallbackTEquip);
                byte[] rawJson = clipJson.toString().getBytes(StandardCharsets.UTF_8);
                byte[] payloadBytes = gzip(rawJson);
                String encoded = Base64.getEncoder().encodeToString(payloadBytes);

                JsonObject meta = new JsonObject();
                meta.addProperty("player_uuid", cap.playerUuid.toString());
                meta.addProperty("encoding", "gzip");
                meta.addProperty("raw_bytes", rawJson.length);
                meta.addProperty("pvp_only", true);

                JsonObject body = new JsonObject();
                body.addProperty("server_id", "game");
                body.addProperty("world", worldName);
                body.addProperty("player_name", cap.playerName);
                String mcVersion = (provider != null && provider.getServerVersion() != null)
                        ? provider.getServerVersion()
                        : "1.21.11";
                body.addProperty("mc_version", mcVersion);
                body.addProperty("model_name", cap.modelName);
                body.addProperty("ac_peak", cap.acPeak);
                body.addProperty("duration_ticks", cap.frames.size());
                body.add("chunk_refs", chunkRefs);
                body.add("meta", meta);
                body.addProperty("frames_base64", encoded);

                String bodyStr = body.toString();
                HttpRequest req = HttpRequest.newBuilder()
                        .uri(URI.create(baseUrl + "/api/atlas/clips"))
                        .timeout(Duration.ofSeconds(25))
                        .header("Content-Type", "application/json")
                        .header("x-api-key", apiKey)
                        .POST(HttpRequest.BodyPublishers.ofString(bodyStr, StandardCharsets.UTF_8))
                        .build();

                HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    clipsUploaded.incrementAndGet();
                    bytesUploaded.addAndGet(bodyStr.length());
                    LogUtil.info("[WardlyAC | Atlas] Uploaded clip for " + cap.playerName
                            + " (" + cap.frames.size() + "t, chunks=" + chunks.size()
                            + ", gz=" + payloadBytes.length + "B, peak=" + String.format("%.1f%%", cap.acPeak * 100.0) + ")");
                } else {
                    LogUtil.warn("[WardlyAC | Atlas] Upload rejected: HTTP " + resp.statusCode());
                }
            } catch (Exception e) {
                LogUtil.warn("[WardlyAC | Atlas] Upload failed: " + e.getMessage());
            }
        });
    }

    private static List<TickFrame> selectChunkAnchors(List<TickFrame> frames) {
        List<TickFrame> anchors = new ArrayList<>(MAX_CHUNK_ANCHORS);
        if (frames.isEmpty()) return anchors;
        anchors.add(frames.get(0));
        double minDistSq = 28.0 * 28.0; // >1.75 chunks away from previous anchor
        for (int i = 40; i < frames.size() && anchors.size() < MAX_CHUNK_ANCHORS; i += 40) {
            TickFrame f = frames.get(i);
            boolean far = true;
            for (TickFrame a : anchors) {
                double dx = f.px - a.px;
                double dz = f.pz - a.pz;
                if (dx * dx + dz * dz < minDistSq) {
                    far = false;
                    break;
                }
            }
            if (far) anchors.add(f);
        }
        return anchors;
    }

    private void rememberUploadedHash(String hash) {
        if (knownUploadedHashes.size() >= MAX_KNOWN_HASHES) {
            knownUploadedHashes.clear();
        }
        knownUploadedHashes.add(hash);
    }

    private static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(256, raw.length / 4));
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(raw);
        }
        return out.toByteArray();
    }

    private void uploadMissingChunks(String baseUrl, String apiKey, List<ChunkPayload> chunks) throws Exception {
        if (chunks.isEmpty()) return;

        Map<String, ChunkPayload> byHash = new HashMap<>(chunks.size());
        JsonArray toCheck = new JsonArray();
        for (ChunkPayload cp : chunks) {
            if (knownUploadedHashes.contains(cp.hash())) {
                chunksDeduplicated.incrementAndGet();
                continue;
            }
            if (byHash.putIfAbsent(cp.hash(), cp) == null) {
                toCheck.add(cp.hash());
            }
        }
        if (toCheck.size() == 0) return;

        JsonObject checkBody = new JsonObject();
        checkBody.add("hashes", toCheck);
        HttpRequest checkReq = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/api/atlas/chunks/check"))
                .timeout(Duration.ofSeconds(6))
                .header("Content-Type", "application/json")
                .header("x-api-key", apiKey)
                .POST(HttpRequest.BodyPublishers.ofString(checkBody.toString(), StandardCharsets.UTF_8))
                .build();

        HttpResponse<String> checkResp = httpClient.send(checkReq, HttpResponse.BodyHandlers.ofString());
        if (checkResp.statusCode() < 200 || checkResp.statusCode() >= 300) return;

        Set<String> missing = new HashSet<>();
        JsonObject parsed = JsonParser.parseString(checkResp.body()).getAsJsonObject();
        if (parsed.has("missing") && parsed.get("missing").isJsonArray()) {
            for (JsonElement el : parsed.getAsJsonArray("missing")) {
                missing.add(el.getAsString());
            }
        }

        // Cache already-present hashes locally so we skip future checks
        for (String h : byHash.keySet()) {
            if (!missing.contains(h)) {
                rememberUploadedHash(h);
                chunksDeduplicated.incrementAndGet();
            }
        }

        for (String hash : missing) {
            ChunkPayload cp = byHash.get(hash);
            if (cp == null) continue;
            HttpRequest putReq = HttpRequest.newBuilder()
                    .uri(URI.create(baseUrl + "/api/atlas/chunks/" + hash))
                    .timeout(Duration.ofSeconds(8))
                    .header("Content-Type", "application/octet-stream")
                    .header("x-api-key", apiKey)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(cp.compressedBytes()))
                    .build();
            HttpResponse<String> putResp = httpClient.send(putReq, HttpResponse.BodyHandlers.ofString());
            if (putResp.statusCode() >= 200 && putResp.statusCode() < 300) {
                rememberUploadedHash(hash);
                chunksUploaded.incrementAndGet();
                bytesUploaded.addAndGet(cp.compressedBytes().length);
            }
        }
    }

    private JsonObject buildReplayClipJson(
            ActiveCapture cap,
            String worldName,
            JsonArray chunkRefs,
            ActorEquipment fallbackPEquip,
            ActorEquipment fallbackTEquip
    ) {
        JsonObject root = new JsonObject();
        root.addProperty("server_id", "game");
        root.addProperty("world", worldName);
        root.addProperty("player_name", cap.playerName);
        root.addProperty("mc_version", "1.21.11");
        root.addProperty("model_name", cap.modelName);
        root.addProperty("ac_peak", cap.acPeak);
        root.add("chunks", chunkRefs);
        root.add("block_diffs", new JsonArray());

        ActorEquipment lastEmittedP = null;
        ActorEquipment lastEmittedT = null;
        String lastEmittedTargetName = null;

        JsonArray ticks = new JsonArray();
        for (int i = 0; i < cap.frames.size(); i++) {
            TickFrame f = cap.frames.get(i);
            JsonObject t = new JsonObject();
            t.addProperty("tick", i);
            t.addProperty("ac_prob", f.acProb);
            t.addProperty("ping_ms", f.pingMs);

            JsonArray actors = new JsonArray();
            JsonObject attacker = new JsonObject();
            attacker.addProperty("entity_id", 1);
            attacker.addProperty("x", f.px);
            attacker.addProperty("y", f.py);
            attacker.addProperty("z", f.pz);
            attacker.addProperty("yaw", f.yaw);
            attacker.addProperty("pitch", f.pitch);
            attacker.addProperty("flags", f.pFlags);
            ActorEquipment curP = f.pEquip != null ? f.pEquip : (i == 0 ? fallbackPEquip : null);
            if (curP != null && !curP.equals(lastEmittedP)) {
                attacker.add("equip", curP.toJsonArray());
                lastEmittedP = curP;
            }
            actors.add(attacker);

            JsonObject target = new JsonObject();
            target.addProperty("entity_id", 2);
            target.addProperty("x", f.tx);
            target.addProperty("y", f.ty);
            target.addProperty("z", f.tz);
            target.addProperty("yaw", f.tYaw);
            target.addProperty("pitch", f.tPitch);
            target.addProperty("flags", f.tFlags);
            if (f.targetName != null && !f.targetName.isEmpty() && !f.targetName.equals(lastEmittedTargetName)) {
                target.addProperty("name", f.targetName);
                lastEmittedTargetName = f.targetName;
            }
            ActorEquipment curT = f.tEquip != null ? f.tEquip : (i == 0 ? fallbackTEquip : null);
            if (curT != null && !curT.equals(lastEmittedT)) {
                target.add("equip", curT.toJsonArray());
                lastEmittedT = curT;
            }
            actors.add(target);

            t.add("actors", actors);
            ticks.add(t);
        }
        root.add("ticks", ticks);
        return root;
    }

    private static String toHttpBase(String wsUrl) {
        if (wsUrl == null || wsUrl.isBlank()) return null;
        String base = wsUrl;
        if (base.startsWith("wss://")) base = "https://" + base.substring(6);
        else if (base.startsWith("ws://")) base = "http://" + base.substring(5);
        int wsIdx = base.indexOf("/ws");
        if (wsIdx > 0) base = base.substring(0, wsIdx);
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base;
    }
}
