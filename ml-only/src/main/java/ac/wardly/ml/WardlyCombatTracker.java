package ac.wardly.ml;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure PacketEvents + Bukkit combat tick tracker (zero Grim code).
 */
public final class WardlyCombatTracker {

    private static final long COMBAT_TIMEOUT_MS = 1800L;
    private static final long SWING_ATTACK_LINK_MS = 65L;
    private static final double MAX_COMBAT_DIST = 4.8;
    private static final double MAX_COMBAT_RESET_DIST = 8.5;
    private static final int MAX_OUT_OF_RANGE_TICKS = 15;
    private static final int PRE_COMBAT_TICKS = 4;
    private static final int DELTA_FLUSH_TICKS = 4;

    private record PreSample(float yaw, float pitch, float dYaw, float dPitch,
                             double px, double py, double pz, double eyeHeight, boolean onGround, int ping) {}

    public static final class PlayerState {
        public float lastYaw, lastPitch;
        public boolean hasLastRotation = false;
        public boolean resetNextRotation = true;
        public boolean pendingTeleportBreak = false;
        public volatile double px, py, pz;
        public volatile double eyeHeight = 1.62;
        public volatile int boundEntityId = -1;
        public boolean hasPrevTickPos = false;
        public double prevTickPx, prevTickPy, prevTickPz;
        public int targetEntityId = -1;
        public int lastEmittedTargetId = -1;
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
        public final Deque<PreSample> preBuffer = new ArrayDeque<>();
        public final List<CombatTick> deltaBatch = new ArrayList<>(8);
    }

    public static final class EntityPos {
        public volatile double x, y, z;
        public volatile double halfWidth = 0.3;
        public volatile double height = 1.8;
    }

    private final WardlyCloudClient cloudClient;
    private final Map<UUID, PlayerState> states = new ConcurrentHashMap<>();
    private final Map<Integer, PlayerState> playersByEntityId = new ConcurrentHashMap<>();
    private final Map<Integer, EntityPos> trackedEntities = new ConcurrentHashMap<>();

    public WardlyCombatTracker(WardlyCloudClient cloudClient) {
        this.cloudClient = cloudClient;
    }

    public PlayerState getState(UUID uuid) {
        return states.computeIfAbsent(uuid, k -> new PlayerState());
    }

    public void bindEntityId(int entityId, PlayerState st) {
        if (entityId > 0 && st.boundEntityId != entityId) {
            int prev = st.boundEntityId;
            if (prev > 0) playersByEntityId.remove(prev, st);
            st.boundEntityId = entityId;
            playersByEntityId.put(entityId, st);
        }
    }

    public void updateEntityPosition(int entityId, double x, double y, double z, double halfWidth, double height) {
        EntityPos pos = trackedEntities.computeIfAbsent(entityId, k -> new EntityPos());
        pos.x = x; pos.y = y; pos.z = z;
        if (halfWidth > 0.05) pos.halfWidth = halfWidth;
        if (height > 0.1) pos.height = height;
    }

    public void updateEntityRelative(int entityId, double dx, double dy, double dz) {
        EntityPos pos = trackedEntities.get(entityId);
        if (pos != null) {
            pos.x += dx; pos.y += dy; pos.z += dz;
        }
    }

    public void removeEntities(int[] ids) {
        if (ids == null) return;
        for (int id : ids) trackedEntities.remove(id);
    }

    public void removePlayer(UUID uuid) {
        if (uuid == null) return;
        PlayerState removed = states.remove(uuid);
        if (removed != null && removed.boundEntityId > 0) {
            playersByEntityId.remove(removed.boundEntityId, removed);
        }
        WardlyBufferManager.INSTANCE.removePlayer(uuid);
        cloudClient.removePlayer(uuid);
    }

    public void handleRespawnOrWorldChange(UUID uuid) {
        PlayerState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.resetNextRotation = true;
            st.pendingTeleportBreak = true;
            st.hasPrevTickPos = false;
            st.preBuffer.clear();
            st.deltaBatch.clear();
            st.wasInCombat = false;
            st.targetEntityId = -1;
            st.lastAttackNs = 0L;
        }
        cloudClient.sendCombatResetBinary(uuid, WardlyBinaryProtocol.RESET_TELEPORT);
    }

    public void handleTeleportConfirm(UUID uuid) {
        PlayerState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.resetNextRotation = true;
            st.pendingTeleportBreak = true;
            st.hasPrevTickPos = false;
            st.preBuffer.clear();
        }
    }

    public void onSwing(UUID uuid, long nowMs) {
        PlayerState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.lastSwingMs = nowMs;
            if (st.targetEntityId == -1 || (nowMs - st.lastCombatMs) > COMBAT_TIMEOUT_MS) return;
            double dx = st.tx - st.px;
            double dy = (st.ty + st.targetHeight * 0.55) - (st.py + st.eyeHeight);
            double dz = st.tz - st.pz;
            if ((dx * dx + dy * dy + dz * dz) <= (MAX_COMBAT_DIST * MAX_COMBAT_DIST)) {
                if (st.lastAttackMs > 0L && (nowMs - st.lastAttackMs) <= SWING_ATTACK_LINK_MS && st.pendingAttacks == 0) return;
                st.pendingSwings++;
            }
        }
    }

    public void onAttack(UUID uuid, String playerName, int entityId, long nowMs, long nowNs) {
        PlayerState st = getState(uuid);
        double tx, ty, tz, hw = 0.3, h = 1.8;
        PlayerState targetPlayer = playersByEntityId.get(entityId);
        if (targetPlayer != null) {
            tx = targetPlayer.px; ty = targetPlayer.py; tz = targetPlayer.pz;
        } else {
            EntityPos ep = trackedEntities.get(entityId);
            if (ep != null) {
                tx = ep.x; ty = ep.y; tz = ep.z; hw = ep.halfWidth; h = ep.height;
            } else {
                return;
            }
        }

        List<CombatTick> flushBeforeSwitch = null;
        int prevTargetId = -1;
        synchronized (st) {
            if (st.targetEntityId != -1 && st.targetEntityId != entityId) {
                if (!st.deltaBatch.isEmpty()) {
                    flushBeforeSwitch = new ArrayList<>(st.deltaBatch);
                    prevTargetId = st.targetEntityId;
                    st.deltaBatch.clear();
                }
                st.preBuffer.clear();
                st.outOfRangeTicks = 0;
                st.lastAttackNs = 0L;
            }
            st.pendingAttackDtNs = st.lastAttackNs > 0L ? Math.min(nowNs - st.lastAttackNs, 5_000_000_000L) : 0L;
            st.lastAttackNs = nowNs;
            st.targetEntityId = entityId;
            st.pendingAttacks++;
            if (st.pendingSwings == 0 && (nowMs - st.lastSwingMs) <= SWING_ATTACK_LINK_MS) st.pendingSwings = 1;
            st.lastCombatMs = nowMs;
            st.tx = tx; st.ty = ty; st.tz = tz;
            st.targetHalfWidth = hw; st.targetHeight = h;
        }

        if (flushBeforeSwitch != null && !flushBeforeSwitch.isEmpty()) {
            cloudClient.sendCombatTicksBinary(uuid, playerName, prevTargetId, flushBeforeSwitch);
        }
    }

    public void recordFlyingTick(
            UUID uuid, String playerName, int ping,
            float yaw, float pitch, double px, double py, double pz,
            double eyeHeight, boolean onGround
    ) {
        PlayerState st = getState(uuid);
        List<CombatTick> batchToSend = null;
        int sendTargetId = -1;
        boolean sendCombatEndReset = false;

        synchronized (st) {
            st.px = px; st.py = py; st.pz = pz;
            st.eyeHeight = eyeHeight > 0.1 ? eyeHeight : 1.62;

            if (!st.hasLastRotation || st.resetNextRotation) {
                st.lastYaw = yaw; st.lastPitch = pitch;
                st.hasLastRotation = true; st.resetNextRotation = false;
                st.pendingTeleportBreak = true; st.hasPrevTickPos = false;
                st.preBuffer.clear();
                return;
            }

            float dYaw = wrapDegrees(yaw - st.lastYaw);
            float dPitch = pitch - st.lastPitch;
            st.lastYaw = yaw; st.lastPitch = pitch;

            long now = System.currentTimeMillis();
            boolean inCombat = (now - st.lastCombatMs) <= COMBAT_TIMEOUT_MS && st.targetEntityId != -1;
            if (!inCombat || !refreshTargetLocked(st)) {
                if (st.wasInCombat) {
                    if (!st.deltaBatch.isEmpty()) {
                        batchToSend = new ArrayList<>(st.deltaBatch);
                        sendTargetId = st.targetEntityId;
                    }
                    sendCombatEndReset = true;
                    st.deltaBatch.clear();
                    st.wasInCombat = false;
                    st.pendingSwings = 0; st.pendingAttacks = 0;
                    st.hasPrevTickPos = false;
                }
                recordPreSampleLocked(st, yaw, pitch, dYaw, dPitch, px, py, pz, st.eyeHeight, onGround, ping);
            } else {
                double dx = st.tx - px;
                double dy = (st.ty + st.targetHeight * 0.55) - (py + st.eyeHeight);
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
                        st.deltaBatch.clear();
                        st.wasInCombat = false;
                        st.hasPrevTickPos = false;
                        recordPreSampleLocked(st, yaw, pitch, dYaw, dPitch, px, py, pz, st.eyeHeight, onGround, ping);
                    }
                } else {
                    st.outOfRangeTicks = 0;
                    if (!st.wasInCombat && !st.preBuffer.isEmpty()) {
                        for (PreSample s : st.preBuffer) {
                            st.deltaBatch.add(buildTickLocked(st, s.yaw, s.pitch, s.dYaw, s.dPitch, s.px, s.py, s.pz, s.eyeHeight, 0, 0, 0, s.onGround ? 1 : 0, 0, s.ping, 0L));
                        }
                        st.preBuffer.clear();
                    }
                    boolean isAtk = st.pendingAttacks > 0;
                    int isSwing = (st.pendingSwings > 0 || isAtk) ? 1 : 0;
                    int tpBreak = st.pendingTeleportBreak ? 1 : 0;
                    long atkDt = isAtk ? st.pendingAttackDtNs : 0L;

                    CombatTick tick = buildTickLocked(st, yaw, pitch, dYaw, dPitch, px, py, pz, st.eyeHeight,
                            1, isSwing, isAtk ? 1 : 0, onGround ? 1 : 0, tpBreak, ping, atkDt);
                    st.pendingSwings = 0; st.pendingAttacks = 0; st.pendingAttackDtNs = 0L; st.pendingTeleportBreak = false;
                    st.wasInCombat = true;
                    if (isAtk) st.lastAttackMs = now;

                    st.deltaBatch.add(tick);
                    if (isAtk || st.deltaBatch.size() >= DELTA_FLUSH_TICKS) {
                        batchToSend = new ArrayList<>(st.deltaBatch);
                        sendTargetId = st.targetEntityId;
                        st.deltaBatch.clear();
                    }
                }
            }
        }

        if (batchToSend != null && !batchToSend.isEmpty()) {
            cloudClient.sendCombatTicksBinary(uuid, playerName, sendTargetId, batchToSend);
        }
        if (sendCombatEndReset) {
            cloudClient.sendCombatResetBinary(uuid, WardlyBinaryProtocol.RESET_COMBAT_END);
        }
    }

    private boolean refreshTargetLocked(PlayerState st) {
        PlayerState tp = playersByEntityId.get(st.targetEntityId);
        if (tp != null) {
            st.tx = tp.px; st.ty = tp.py; st.tz = tp.pz;
            return true;
        }
        EntityPos ep = trackedEntities.get(st.targetEntityId);
        if (ep != null) {
            st.tx = ep.x; st.ty = ep.y; st.tz = ep.z;
            st.targetHalfWidth = ep.halfWidth; st.targetHeight = ep.height;
            return true;
        }
        return false;
    }

    private void recordPreSampleLocked(PlayerState st, float yaw, float pitch, float dYaw, float dPitch,
                                       double px, double py, double pz, double eyeHeight, boolean onGround, int ping) {
        if (Math.abs(dYaw) > 100.0f || Math.abs(dPitch) > 90.0f) { st.preBuffer.clear(); return; }
        st.preBuffer.addLast(new PreSample(yaw, pitch, dYaw, dPitch, px, py, pz, eyeHeight, onGround, ping));
        while (st.preBuffer.size() > PRE_COMBAT_TICKS) st.preBuffer.removeFirst();
    }

    private CombatTick buildTickLocked(
            PlayerState st, float yaw, float pitch, float dYaw, float dPitch,
            double px, double py, double pz, double eyeHeight,
            int hasTarget, int isSwing, int isAttack, int onGround, int tpBreak, int ping, long atkDtNs
    ) {
        double dx = st.tx - px;
        double dy = (st.ty + st.targetHeight * 0.55) - (py + eyeHeight);
        double dz = st.tz - pz;
        double dist = Math.sqrt(dx * dx + dy * dy + dz * dz);
        double targetYaw = Math.toDegrees(Math.atan2(-dx, dz));
        double rawAngle = Math.abs(wrapDegrees((float) targetYaw - yaw));
        double angleDiff = Math.max(0.0, rawAngle);

        double pdx = Double.NaN, pdy = Double.NaN, pdz = Double.NaN;
        if (st.hasPrevTickPos && tpBreak == 0) {
            pdx = px - st.prevTickPx; pdy = py - st.prevTickPy; pdz = pz - st.prevTickPz;
        }
        st.prevTickPx = px; st.prevTickPy = py; st.prevTickPz = pz; st.hasPrevTickPos = true;

        int switched = (st.lastEmittedTargetId != -1 && st.targetEntityId != -1 && st.targetEntityId != st.lastEmittedTargetId) ? 1 : 0;
        if (st.targetEntityId != -1) st.lastEmittedTargetId = st.targetEntityId;

        return new CombatTick(++st.tickCounter, yaw, pitch, dYaw, dPitch, px, py, pz, st.tx, st.ty, st.tz,
                dist, angleDiff, eyeHeight, st.targetHeight, st.targetHalfWidth,
                hasTarget, isSwing, isAttack, onGround, tpBreak, ping, atkDtNs, pdx, pdy, pdz, switched, 0, 0);
    }

    public void seedFromBukkitEntity(Entity e) {
        if (e == null) return;
        Location loc = e.getLocation();
        BoundingBox bb = e.getBoundingBox();
        double hw = Math.max(0.3, (bb.getWidthX() + bb.getWidthZ()) * 0.25);
        double h = Math.max(0.5, bb.getHeight());
        updateEntityPosition(e.getEntityId(), loc.getX(), loc.getY(), loc.getZ(), hw, h);
    }

    private static float wrapDegrees(float v) {
        float r = v % 360.0f;
        if (r >= 180.0f) r -= 360.0f;
        if (r < -180.0f) r += 360.0f;
        return r;
    }
}
