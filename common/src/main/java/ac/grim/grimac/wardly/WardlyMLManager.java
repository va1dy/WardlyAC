package ac.grim.grimac.wardly;

import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.data.packetentity.PacketEntity;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class WardlyMLManager {

    public static final WardlyMLManager INSTANCE = new WardlyMLManager();

    private record PreCombatSample(
            float yaw,
            float pitch,
            float deltaYaw,
            float deltaPitch,
            double px,
            double py,
            double pz,
            double eyeHeight,
            boolean onGround,
            int ping
    ) {}

    public static class PlayerCombatState {
        public float lastYaw, lastPitch;
        public boolean hasLastRotation = false;
        public boolean resetNextRotation = true;
        public boolean pendingTeleportBreak = false;
        public volatile double px, py, pz;
        public volatile float liveYaw, livePitch;
        public volatile boolean liveOnGround = true;
        public volatile long liveLastSwingMs = 0L;
        public volatile UUID playerUuid;
        public volatile String playerName;
        public boolean hasPrevTickPos = false;
        public double prevTickPx, prevTickPy, prevTickPz;
        public int lastEmittedTargetId = -1;
        public volatile int boundEntityId = -1;
        public volatile double eyeHeight = 1.62;
        public boolean onGround = true;
        public int targetEntityId = -1;
        public double tx, ty, tz;
        public double targetHalfWidth = 0.3;
        public double targetHeight = 1.8;
        public long lastCombatMs = 0L;
        public long lastAttackMs = 0L;
        public long lastAttackNs = 0L;
        public long lastSwingMs = 0L;
        public long pendingAttackDtNs = 0L;
        public long tickCounter = 0L;
        public int outOfRangeTicks = 0;
        public int pendingSwings = 0;
        public int pendingAttacks = 0;
        public boolean wasInCombat = false;
        public final Deque<PreCombatSample> preBuffer = new ArrayDeque<>();
        public final List<CombatTick> deltaBatch = new ArrayList<>(8);
    }

    public static final class TrainSession {
        private final String baseSessionId;
        private final String label;
        private final String dataset;
        private final List<CombatTick> batch = new ArrayList<>();
        private int segmentIndex = 0;

        public TrainSession(String baseSessionId, String label, String dataset) {
            this.baseSessionId = baseSessionId;
            this.label = label;
            this.dataset = dataset;
        }

        public String currentSessionId() {
            return segmentIndex == 0 ? baseSessionId : (baseSessionId + "_s" + segmentIndex);
        }

        public String label() {
            return label;
        }

        public synchronized void addAndFlushIfFull(CombatTick tick, WardlyCloudClient cloudClient) {
            batch.add(tick);
            if (batch.size() >= TRAIN_FLUSH_BATCH_SIZE) {
                cloudClient.sendTrainBatch(currentSessionId(), label, dataset, new ArrayList<>(batch));
                batch.clear();
            }
        }

        public synchronized void breakSegment(WardlyCloudClient cloudClient) {
            if (!batch.isEmpty()) {
                cloudClient.sendTrainBatch(currentSessionId(), label, dataset, new ArrayList<>(batch));
                batch.clear();
            }
            segmentIndex++;
        }

        public synchronized int finish(WardlyCloudClient cloudClient) {
            int count = batch.size();
            if (count > 0) {
                cloudClient.sendTrainBatch(currentSessionId(), label, dataset, new ArrayList<>(batch));
                batch.clear();
            }
            return count;
        }
    }

    private final WardlyCloudClient cloudClient = new WardlyCloudClient();
    private final FakePlayerManager fakePlayerManager = new FakePlayerManager();
    private final WardlyAuraCollector auraCollector = new WardlyAuraCollector();
    private final WardlyTriggerCollector triggerCollector = new WardlyTriggerCollector();
    private volatile InspectMenuService inspectMenuService;
    private volatile PunishmentService punishmentService;
    private volatile Runnable commandRefreshHook;
    private final Map<UUID, PlayerCombatState> states = new ConcurrentHashMap<>();
    private final Map<Integer, PlayerCombatState> statesByEntityId = new ConcurrentHashMap<>();
    private final Map<UUID, TrainSession> trainSessions = new ConcurrentHashMap<>();

    private static final long COMBAT_TIMEOUT_MS = 1800L;
    private static final long SWING_ATTACK_LINK_MS = 65L;
    private static final double MAX_COMBAT_DIST = 4.8;
    private static final double MAX_COMBAT_RESET_DIST = 8.5;
    private static final int MAX_OUT_OF_RANGE_TICKS = 15;
    private static final int PRE_COMBAT_TICKS = 4;
    private static final int DELTA_FLUSH_TICKS = 4;
    private static final int TRAIN_FLUSH_BATCH_SIZE = 40;

    private WardlyMLManager() {}

    public void start() {
        cloudClient.connect();
    }

    public void stop() {
        fakePlayerManager.shutdown();
        OverheadStatsManager.INSTANCE.shutdown();
        cloudClient.close();
    }

    public WardlyCloudClient getCloudClient() {
        return cloudClient;
    }

    public FakePlayerManager getFakePlayerManager() {
        return fakePlayerManager;
    }

    public WardlyAuraCollector getAuraCollector() {
        return auraCollector;
    }

    public WardlyTriggerCollector getTriggerCollector() {
        return triggerCollector;
    }

    public void setInspectMenuService(InspectMenuService inspectMenuService) {
        this.inspectMenuService = inspectMenuService;
    }

    public InspectMenuService getInspectMenuService() {
        return inspectMenuService;
    }

    public void setPunishmentService(PunishmentService punishmentService) {
        this.punishmentService = punishmentService;
    }

    public PunishmentService getPunishmentService() {
        return punishmentService;
    }

    public void setCommandRefreshHook(Runnable hook) {
        this.commandRefreshHook = hook;
    }

    public void refreshPlayerCommands() {
        Runnable hook = this.commandRefreshHook;
        if (hook != null) {
            hook.run();
        }
    }

    public PlayerCombatState getState(UUID uuid) {
        return states.computeIfAbsent(uuid, k -> new PlayerCombatState());
    }

    public void bindEntityId(int entityId, PlayerCombatState state) {
        if (entityId > 0 && state.boundEntityId != entityId) {
            int prev = state.boundEntityId;
            if (prev > 0) {
                statesByEntityId.remove(prev, state);
            }
            state.boundEntityId = entityId;
            statesByEntityId.put(entityId, state);
        }
    }

    public PlayerCombatState getStateByEntityId(int entityId) {
        return statesByEntityId.get(entityId);
    }

    public void removePlayer(UUID uuid) {
        if (uuid == null) return;
        stopTraining(uuid);
        PlayerCombatState removed = states.remove(uuid);
        if (removed != null) {
            synchronized (removed) {
                removed.deltaBatch.clear();
                removed.preBuffer.clear();
            }
            if (removed.boundEntityId > 0) {
                statesByEntityId.remove(removed.boundEntityId, removed);
            } else {
                statesByEntityId.values().removeIf(v -> v == removed);
            }
        }
        WardlyAtlasRecorder.INSTANCE.removePlayer(uuid);
        auraCollector.removePlayer(uuid);
        triggerCollector.removePlayer(uuid);
        OverheadStatsManager.INSTANCE.removePlayer(uuid);
        WardlyBufferManager.INSTANCE.removePlayer(uuid);
        cloudClient.removePlayer(uuid);
    }

    /** Universal legit recording: captures melee + trigger + crystal + anchor simultaneously. */
    public void startTrainingAllLegit(UUID uuid) {
        stopTraining(uuid);
        String baseSessionId = uuid.toString().substring(0, 8) + "_" + System.currentTimeMillis();
        trainSessions.put(uuid, new TrainSession(baseSessionId, "legit", "combat"));
        triggerCollector.startTraining(uuid, "legit");
        auraCollector.startTrainingAllLegit(uuid);
    }

    /** Targeted module recording: killaura | trigger | crystal | anchor | test with cheat | legit. */
    public void startTrainingModule(UUID uuid, String module, String label) {
        stopTraining(uuid);
        String normLabel = "legit".equals(label) ? "legit" : "cheat";
        switch (module) {
            case "killaura", "combat" -> {
                String baseSessionId = uuid.toString().substring(0, 8) + "_" + System.currentTimeMillis();
                trainSessions.put(uuid, new TrainSession(baseSessionId, normLabel, "combat"));
            }
            case "test" -> {
                String baseSessionId = uuid.toString().substring(0, 8) + "_" + System.currentTimeMillis();
                trainSessions.put(uuid, new TrainSession(baseSessionId, normLabel, "test"));
            }
            case "trigger" -> triggerCollector.startTraining(uuid, normLabel);
            case "crystal" -> auraCollector.startTraining(uuid, "crystal", normLabel);
            case "anchor" -> auraCollector.startTraining(uuid, "anchor", normLabel);
            default -> {
                String baseSessionId = uuid.toString().substring(0, 8) + "_" + System.currentTimeMillis();
                trainSessions.put(uuid, new TrainSession(baseSessionId, normLabel, "combat"));
            }
        }
    }

    public int stopTraining(UUID uuid) {
        int total = auraCollector.stopTraining(uuid, cloudClient);
        total += triggerCollector.stopTraining(uuid, cloudClient);
        TrainSession session = trainSessions.remove(uuid);
        if (session != null) {
            total += session.finish(cloudClient);
        }
        return total;
    }

    public boolean isTraining(UUID uuid) {
        return trainSessions.containsKey(uuid)
                || auraCollector.isTraining(uuid)
                || triggerCollector.isTraining(uuid);
    }

    public int getActiveTrainCount() {
        return trainSessions.size() + auraCollector.getActiveTrainCount() + triggerCollector.getActiveTrainCount();
    }

    /** Full reset on respawn or world change (NOT minor Grim setbacks). */
    public void handleRespawnOrWorldChange(UUID uuid) {
        if (uuid == null) return;
        auraCollector.handleTeleportOrRespawn(uuid);
        triggerCollector.resetCombat(uuid);
        PlayerCombatState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.resetNextRotation = true;
            st.pendingTeleportBreak = true;
            st.hasPrevTickPos = false;
            st.preBuffer.clear();
            endCombatLocked(uuid, st, true);
        }
        cloudClient.sendCombatResetBinary(uuid, WardlyBinaryProtocol.RESET_TELEPORT);
    }

    /** Soft reset on client TELEPORT_CONFIRM: prevents deltaYaw spike without wiping active fight history. */
    public void handleTeleportConfirm(UUID uuid) {
        if (uuid == null) return;
        auraCollector.handleTeleportOrRespawn(uuid);
        PlayerCombatState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.resetNextRotation = true;
            st.pendingTeleportBreak = true;
            st.hasPrevTickPos = false;
            st.preBuffer.clear();
        }
    }

    public void onSwing(UUID uuid, long nowMs) {
        if (uuid == null) return;
        PlayerCombatState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.lastSwingMs = nowMs;
            st.liveLastSwingMs = nowMs;
            // Only count swing toward combat miss ratio if in active melee range
            if (st.targetEntityId == -1 || (nowMs - st.lastCombatMs) > COMBAT_TIMEOUT_MS) {
                return;
            }
            double dx = st.tx - st.px;
            double dy = (st.ty + st.targetHeight * 0.55) - (st.py + st.eyeHeight);
            double dz = st.tz - st.pz;
            if ((dx * dx + dy * dy + dz * dz) <= (MAX_COMBAT_DIST * MAX_COMBAT_DIST)) {
                // Avoid double-counting a swing packet that arrived right after an attack on a tick boundary
                if (st.lastAttackMs > 0L && (nowMs - st.lastAttackMs) <= SWING_ATTACK_LINK_MS && st.pendingAttacks == 0) {
                    return;
                }
                st.pendingSwings++;
                triggerCollector.onSwing(uuid);
            }
        }
    }

    public void onAttack(
            UUID uuid,
            String playerName,
            int entityId,
            double tx,
            double ty,
            double tz,
            double targetHalfWidth,
            double targetHeight,
            long nowMs,
            long nowNs
    ) {
        PlayerCombatState st = getState(uuid);
        List<CombatTick> flushBeforeSwitch = null;
        int prevTargetId = -1;

        synchronized (st) {
            // On target switch (2v1 / MultiAura): flush current target's delta ticks to server (do NOT wipe server history!)
            if (st.targetEntityId != -1 && st.targetEntityId != entityId) {
                if (!st.deltaBatch.isEmpty()) {
                    flushBeforeSwitch = new ArrayList<>(st.deltaBatch);
                    prevTargetId = st.targetEntityId;
                    st.deltaBatch.clear();
                }
                st.preBuffer.clear();
                st.outOfRangeTicks = 0;
                st.lastAttackNs = 0L;
                triggerCollector.resetCombat(uuid);
                breakTrainSegmentIfNeeded(uuid, st);
            }

            st.pendingAttackDtNs = st.lastAttackNs > 0L ? Math.min(nowNs - st.lastAttackNs, 5_000_000_000L) : 0L;
            st.lastAttackNs = nowNs;
            st.targetEntityId = entityId;
            st.pendingAttacks++;
            // Link 1.8 pre-attack ANIMATION packet within SWING_ATTACK_LINK_MS so hit is not recorded as swing=0
            if (st.pendingSwings == 0 && (nowMs - st.lastSwingMs) <= SWING_ATTACK_LINK_MS) {
                st.pendingSwings = 1;
            }
            st.lastCombatMs = nowMs;
            st.tx = tx;
            st.ty = ty;
            st.tz = tz;
            st.targetHalfWidth = targetHalfWidth;
            st.targetHeight = targetHeight;
        }

        if (flushBeforeSwitch != null && !flushBeforeSwitch.isEmpty()) {
            cloudClient.sendCombatTicksBinary(uuid, playerName, prevTargetId, flushBeforeSwitch);
        }
    }

    public void recordCombatTick(
            UUID uuid,
            String playerName,
            GrimPlayer grimPlayer,
            int ping,
            float yaw,
            float pitch,
            double px,
            double py,
            double pz,
            boolean onGround,
            boolean isTeleport
    ) {
        PlayerCombatState st = getState(uuid);
        List<CombatTick> batchToSend = null;
        int sendTargetId = -1;
        boolean sendCombatEndReset = false;
        CombatTick atlasTick = null;
        int atlasTargetId = -1;
        long atlasNowMs = 0L;

        double eyeHeight = grimPlayer != null ? grimPlayer.getEyeHeight() : 1.62;
        if (eyeHeight <= 0.1 || Double.isNaN(eyeHeight)) {
            eyeHeight = 1.62;
        }

        synchronized (st) {
            st.playerUuid = uuid;
            st.playerName = playerName;
            st.px = px;
            st.py = py;
            st.pz = pz;
            st.liveYaw = yaw;
            st.livePitch = pitch;
            st.liveOnGround = onGround;
            st.eyeHeight = eyeHeight;
            st.onGround = onGround;

            // Reset rotation baseline on first tick or after teleport to prevent fake deltaYaw spikes
            if (!st.hasLastRotation || st.resetNextRotation || isTeleport) {
                st.lastYaw = yaw;
                st.lastPitch = pitch;
                st.hasLastRotation = true;
                st.resetNextRotation = false;
                st.pendingTeleportBreak = true;
                st.hasPrevTickPos = false;
                st.preBuffer.clear();
                return;
            }

            float dYaw = wrapDegrees(yaw - st.lastYaw);
            float dPitch = pitch - st.lastPitch;
            st.lastYaw = yaw;
            st.lastPitch = pitch;

            long now = System.currentTimeMillis();
            boolean inCombat = (now - st.lastCombatMs) <= COMBAT_TIMEOUT_MS && st.targetEntityId != -1;
            if (!inCombat) {
                if (st.wasInCombat) {
                    if (!st.deltaBatch.isEmpty()) {
                        batchToSend = new ArrayList<>(st.deltaBatch);
                        sendTargetId = st.targetEntityId;
                    }
                    sendCombatEndReset = true;
                    endCombatLocked(uuid, st, false);
                }
                recordPreCombatSampleLocked(st, yaw, pitch, dYaw, dPitch, px, py, pz, eyeHeight, onGround, ping);
            } else if (!refreshTargetPositionLocked(st, grimPlayer)) {
                if (st.wasInCombat) {
                    if (!st.deltaBatch.isEmpty()) {
                        batchToSend = new ArrayList<>(st.deltaBatch);
                        sendTargetId = st.targetEntityId;
                    }
                    sendCombatEndReset = true;
                }
                endCombatLocked(uuid, st, true);
                recordPreCombatSampleLocked(st, yaw, pitch, dYaw, dPitch, px, py, pz, eyeHeight, onGround, ping);
            } else {
                double dx = st.tx - px;
                double targetCenterY = st.ty + st.targetHeight * 0.55;
                double dy = targetCenterY - (py + eyeHeight);
                double dz = st.tz - pz;
                double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (dist > MAX_COMBAT_DIST) {
                    st.outOfRangeTicks++;
                    if (dist > MAX_COMBAT_RESET_DIST || st.outOfRangeTicks > MAX_OUT_OF_RANGE_TICKS) {
                        if (st.wasInCombat) {
                            if (!st.deltaBatch.isEmpty()) {
                                batchToSend = new ArrayList<>(st.deltaBatch);
                                sendTargetId = st.targetEntityId;
                            }
                            sendCombatEndReset = true;
                        }
                        endCombatLocked(uuid, st, false);
                        recordPreCombatSampleLocked(st, yaw, pitch, dYaw, dPitch, px, py, pz, eyeHeight, onGround, ping);
                    } else {
                        breakTrainSegmentIfNeeded(uuid, st);
                    }
                } else {
                    st.outOfRangeTicks = 0;
                    TrainSession session = trainSessions.get(uuid);

                    if (!st.wasInCombat && !st.preBuffer.isEmpty()) {
                        seedFromPreBufferLocked(st, session);
                    }

                    boolean isAttackNow = st.pendingAttacks > 0;
                    int isSwingNow = (st.pendingSwings > 0 || isAttackNow) ? 1 : 0;
                    int teleportBreak = st.pendingTeleportBreak ? 1 : 0;
                    long attackDtNs = isAttackNow ? st.pendingAttackDtNs : 0L;

                    CombatTick tick = buildCombatTickLocked(
                            st, yaw, pitch, dYaw, dPitch, px, py, pz, eyeHeight,
                            1,
                            isSwingNow,
                            isAttackNow ? 1 : 0,
                            onGround ? 1 : 0,
                            teleportBreak,
                            ping,
                            attackDtNs
                    );
                    double targetTx = st.tx, targetTy = st.ty, targetTz = st.tz, targetH = st.targetHeight;
                    st.pendingSwings = 0;
                    st.pendingAttacks = 0;
                    st.pendingAttackDtNs = 0L;
                    st.pendingTeleportBreak = false;
                    st.wasInCombat = true;

                    if (isAttackNow) {
                        st.lastAttackMs = now;
                    }

                    triggerCollector.onCombatTick(
                            uuid, playerName, yaw, pitch,
                            px, py, pz, eyeHeight, targetTx, targetTy, targetTz, targetH,
                            dist, onGround, isAttackNow, attackDtNs, cloudClient
                    );

                    if (session != null) {
                        session.addAndFlushIfFull(tick, cloudClient);
                    } else {
                        atlasTick = tick;
                        atlasTargetId = st.targetEntityId;
                        atlasNowMs = now;
                        // Stream delta ticks in compact binary batches; flush immediately on every attack tick!
                        st.deltaBatch.add(tick);
                        if (isAttackNow || st.deltaBatch.size() >= DELTA_FLUSH_TICKS) {
                            batchToSend = new ArrayList<>(st.deltaBatch);
                            sendTargetId = st.targetEntityId;
                            st.deltaBatch.clear();
                        }
                    }
                }
            }
        }

        // Record Atlas replay frame EVERY tick for PvP (real player targets only — never record mobs as players),
        // using the target's exact un-smeared client position & rotation.
        if (atlasTick != null) {
            PlayerCombatState targetState = atlasTargetId >= 0 ? statesByEntityId.get(atlasTargetId) : null;
            if (targetState != null && targetState.playerUuid != null
                    && targetState.playerName != null && !targetState.playerName.isEmpty()) {
                double rtx = targetState.px;
                double rty = targetState.py;
                double rtz = targetState.pz;
                float tYaw = targetState.liveYaw;
                float tPitch = targetState.livePitch;
                boolean tOnGround = targetState.liveOnGround;
                boolean tSwing = (atlasNowMs - targetState.liveLastSwingMs) <= 60L;
                WardlyAtlasRecorder.INSTANCE.recordTick(
                        uuid,
                        atlasTick.px(), atlasTick.py(), atlasTick.pz(), atlasTick.yaw(), atlasTick.pitch(),
                        rtx, rty, rtz, tYaw, tPitch,
                        atlasTick.isSwing() != 0, atlasTick.isAttack() != 0, atlasTick.onGround() != 0, atlasTick.ping(),
                        targetState.playerUuid, targetState.playerName, tSwing, tOnGround
                );
            }
        }

        if (batchToSend != null && !batchToSend.isEmpty()) {
            cloudClient.sendCombatTicksBinary(uuid, playerName, sendTargetId, batchToSend);
        }
        if (sendCombatEndReset) {
            cloudClient.sendCombatResetBinary(uuid, WardlyBinaryProtocol.RESET_COMBAT_END);
        }
    }

    private void recordPreCombatSampleLocked(
            PlayerCombatState st,
            float yaw, float pitch, float dYaw, float dPitch,
            double px, double py, double pz, double eyeHeight,
            boolean onGround, int ping
    ) {
        if (Math.abs(dYaw) > 100.0f || Math.abs(dPitch) > 90.0f) {
            st.preBuffer.clear();
            return;
        }
        st.preBuffer.addLast(new PreCombatSample(yaw, pitch, dYaw, dPitch, px, py, pz, eyeHeight, onGround, ping));
        while (st.preBuffer.size() > PRE_COMBAT_TICKS) {
            st.preBuffer.removeFirst();
        }
    }

    private void seedFromPreBufferLocked(PlayerCombatState st, TrainSession session) {
        List<PreCombatSample> all = new ArrayList<>(st.preBuffer);
        st.preBuffer.clear();

        int firstValid = all.size();
        for (int i = all.size() - 1; i >= 0; i--) {
            PreCombatSample s = all.get(i);
            double dx = st.tx - s.px;
            double dy = (st.ty + st.targetHeight * 0.55) - (s.py + s.eyeHeight);
            double dz = st.tz - s.pz;
            if ((dx * dx + dy * dy + dz * dz) <= (MAX_COMBAT_DIST * MAX_COMBAT_DIST)) {
                firstValid = i;
            } else {
                break;
            }
        }

        for (int i = firstValid; i < all.size(); i++) {
            PreCombatSample s = all.get(i);
            CombatTick seeded = buildCombatTickLocked(
                    st, s.yaw, s.pitch, s.deltaYaw, s.deltaPitch, s.px, s.py, s.pz, s.eyeHeight,
                    0, 0, 0, s.onGround ? 1 : 0, 0, s.ping, 0L
            );
            if (session != null) {
                session.addAndFlushIfFull(seeded, cloudClient);
            } else {
                st.deltaBatch.add(seeded);
            }
        }
    }

    private CombatTick buildCombatTickLocked(
            PlayerCombatState st,
            float yaw, float pitch, float dYaw, float dPitch,
            double px, double py, double pz, double eyeHeight,
            int hasTarget, int isSwing, int isAttack, int onGround, int isTeleportBreak, int ping, long attackDtNs
    ) {
        double dx = st.tx - px;
        double targetCenterY = st.ty + st.targetHeight * 0.55;
        double dy = targetCenterY - (py + eyeHeight);
        double dz = st.tz - pz;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double rawAngle = Math.abs(wrapDegrees((float) targetYaw - yaw));
        double extraRadiusDeg = st.targetHalfWidth > 0.35
                ? Math.toDegrees(Math.atan2(st.targetHalfWidth - 0.3, Math.max(1.0, dist)))
                : 0.0;
        double angleDiff = Math.max(0.0, rawAngle - extraRadiusDeg);

        double pdx = Double.NaN, pdy = Double.NaN, pdz = Double.NaN;
        if (st.hasPrevTickPos && isTeleportBreak == 0) {
            pdx = px - st.prevTickPx;
            pdy = py - st.prevTickPy;
            pdz = pz - st.prevTickPz;
        }
        st.prevTickPx = px;
        st.prevTickPy = py;
        st.prevTickPz = pz;
        st.hasPrevTickPos = true;

        int targetSwitched = (st.lastEmittedTargetId != -1 && st.targetEntityId != -1 && st.targetEntityId != st.lastEmittedTargetId) ? 1 : 0;
        if (st.targetEntityId != -1) {
            st.lastEmittedTargetId = st.targetEntityId;
        }

        return new CombatTick(
                ++st.tickCounter,
                yaw, pitch, dYaw, dPitch,
                px, py, pz, st.tx, st.ty, st.tz,
                dist, angleDiff,
                eyeHeight, st.targetHeight, st.targetHalfWidth,
                hasTarget, isSwing, isAttack, onGround, isTeleportBreak, ping, attackDtNs,
                pdx, pdy, pdz, targetSwitched, 0, 0
        );
    }

    private boolean refreshTargetPositionLocked(PlayerCombatState st, GrimPlayer grimPlayer) {
        FakePlayerManager.FakeBot bot = fakePlayerManager.getBot(st.targetEntityId);
        if (bot != null) {
            st.tx = bot.x;
            st.ty = bot.y;
            st.tz = bot.z;
            st.targetHalfWidth = 0.3;
            st.targetHeight = 1.8;
            return true;
        }

        if (grimPlayer != null) {
            PacketEntity target = grimPlayer.compensatedEntities.getEntity(st.targetEntityId);
            if (target != null) {
                var box = target.getPossibleLocationBoxes();
                st.tx = (box.minX + box.maxX) * 0.5;
                st.ty = box.minY;
                st.tz = (box.minZ + box.maxZ) * 0.5;
                st.targetHalfWidth = Math.max(0.3, (box.maxX - box.minX) * 0.5);
                st.targetHeight = Math.max(0.5, box.maxY - box.minY);
                return true;
            }
            return false;
        }

        PlayerCombatState targetPlayer = statesByEntityId.get(st.targetEntityId);
        if (targetPlayer != null) {
            st.tx = targetPlayer.px;
            st.ty = targetPlayer.py;
            st.tz = targetPlayer.pz;
            return true;
        }
        return false;
    }

    private void endCombatLocked(UUID uuid, PlayerCombatState st, boolean clearTarget) {
        st.pendingSwings = 0;
        st.pendingAttacks = 0;
        st.pendingAttackDtNs = 0L;
        st.outOfRangeTicks = 0;
        st.hasPrevTickPos = false;
        st.deltaBatch.clear();
        if (clearTarget) {
            st.targetEntityId = -1;
            st.lastAttackNs = 0L;
        }
        triggerCollector.resetCombat(uuid);
        breakTrainSegmentIfNeeded(uuid, st);
    }

    private void breakTrainSegmentIfNeeded(UUID uuid, PlayerCombatState st) {
        if (!st.wasInCombat) return;
        st.wasInCombat = false;
        TrainSession session = trainSessions.get(uuid);
        if (session != null) {
            session.breakSegment(cloudClient);
        }
    }

    private static float wrapDegrees(float value) {
        float v = value % 360.0f;
        if (v >= 180.0f) v -= 360.0f;
        if (v < -180.0f) v += 360.0f;
        return v;
    }
}
