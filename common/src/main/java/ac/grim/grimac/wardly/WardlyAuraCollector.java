package ac.grim.grimac.wardly;

import ac.grim.grimac.player.GrimPlayer;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.item.type.ItemTypes;
import com.github.retrooper.packetevents.protocol.player.InteractionHand;
import com.github.retrooper.packetevents.protocol.world.BlockFace;
import com.github.retrooper.packetevents.protocol.world.states.type.StateType;
import com.github.retrooper.packetevents.protocol.world.states.type.StateTypes;
import com.github.retrooper.packetevents.util.Vector3i;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin raw-event collector for smooth CrystalAura and AnchorAura ML detection.
 * Captures packet timestamps and raw rotation deltas only; all ML logic runs on the cloud server.
 */
public class WardlyAuraCollector {

    public static final int ROT_SAMPLE_LEN = 8; // 5 pre/action ticks + 3 post-action ticks
    private static final int PRE_ROT_TICKS = 5;
    private static final int POST_ROT_TICKS = 3;
    private static final int CRYSTAL_WINDOW = 4;
    private static final int ANCHOR_WINDOW = 3;
    private static final long ACTION_TIMEOUT_MS = 2500L;
    private static final double MAX_CYCLE_GAP_MS = 5000.0;

    private static final class PendingFinalize {
        final String kind;
        final long tick;
        final long actionMs;
        final double swapToPlaceMs;
        final double step1ToStep2Ms;
        final double step2ToStep3Ms;
        double postSwapMs = -1.0;
        final double cycleGapMs;
        final int swapsCount;
        final int swingsCount;
        final double angle1;
        final double angle2;
        final double angle3;
        final double dist;
        final float[] rawDyaw = new float[ROT_SAMPLE_LEN];
        final float[] rawDpitch = new float[ROT_SAMPLE_LEN];
        int filled = PRE_ROT_TICKS;

        PendingFinalize(
                String kind, long tick, long actionMs,
                double swapToPlaceMs, double step1ToStep2Ms, double step2ToStep3Ms, double cycleGapMs,
                int swapsCount, int swingsCount,
                double angle1, double angle2, double angle3, double dist,
                float[] preDyaw, float[] preDpitch
        ) {
            this.kind = kind;
            this.tick = tick;
            this.actionMs = actionMs;
            this.swapToPlaceMs = swapToPlaceMs;
            this.step1ToStep2Ms = step1ToStep2Ms;
            this.step2ToStep3Ms = step2ToStep3Ms;
            this.cycleGapMs = cycleGapMs;
            this.swapsCount = swapsCount;
            this.swingsCount = swingsCount;
            this.angle1 = angle1;
            this.angle2 = angle2;
            this.angle3 = angle3;
            this.dist = dist;
            System.arraycopy(preDyaw, 0, this.rawDyaw, 0, PRE_ROT_TICKS);
            System.arraycopy(preDpitch, 0, this.rawDpitch, 0, PRE_ROT_TICKS);
        }

        AuraEvent build() {
            return new AuraEvent(
                    kind, tick, swapToPlaceMs, step1ToStep2Ms, step2ToStep3Ms,
                    postSwapMs, cycleGapMs, swapsCount, swingsCount,
                    angle1, angle2, angle3, dist, rawDyaw, rawDpitch
            );
        }
    }

    private static final class AuraTrainSession {
        final String sessionId;
        final String kind;  // "crystal" or "anchor"
        final String label; // "legit" or "cheat"
        final List<AuraEvent> batch = new ArrayList<>();

        AuraTrainSession(String sessionId, String kind, String label) {
            this.sessionId = sessionId;
            this.kind = kind;
            this.label = label;
        }

        synchronized void addAndFlush(AuraEvent ev, WardlyCloudClient cloudClient) {
            batch.add(ev);
            if (batch.size() >= 4) {
                cloudClient.sendAuraTrainBatch(kind, sessionId, label, new ArrayList<>(batch));
                batch.clear();
            }
        }

        synchronized int finish(WardlyCloudClient cloudClient) {
            int count = batch.size();
            if (count > 0) {
                cloudClient.sendAuraTrainBatch(kind, sessionId, label, new ArrayList<>(batch));
                batch.clear();
            }
            return count;
        }
    }

    private static final class AuraState {
        long tickCounter = 0L;
        float lastYaw = 0f, lastPitch = 0f;
        double px = 0.0, py = 0.0, pz = 0.0;
        boolean hasLastRot = false;
        final float[] recentDyaw = new float[PRE_ROT_TICKS];
        final float[] recentDpitch = new float[PRE_ROT_TICKS];
        int recentIdx = 0;

        long lastSwapMs = 0L;

        // Crystal tracking
        long crystalPlaceMs = 0L;
        double crystalSwapToPlaceMs = -1.0;
        double crystalPlaceAngle = 0.0;
        int crystalSwaps = 0;
        int crystalSwings = 0;
        long lastCrystalCycleMs = 0L;

        // Anchor tracking
        long anchorPlaceMs = 0L;
        long anchorChargeMs = 0L;
        int anchorX, anchorY, anchorZ;
        boolean anchorHasPos = false;
        boolean anchorCharged = false;
        double anchorSwapToPlaceMs = -1.0;
        double anchorPlaceToChargeMs = -1.0;
        double anchorPlaceAngle = 0.0;
        double anchorChargeAngle = 0.0;
        int anchorSwaps = 0;
        int anchorSwings = 0;
        long lastAnchorCycleMs = 0L;

        final List<PendingFinalize> pending = new ArrayList<>();
        final Deque<AuraEvent> crystalWindow = new ArrayDeque<>();
        final Deque<AuraEvent> anchorWindow = new ArrayDeque<>();
        long lastCrystalWindowMs = 0L;
        long lastAnchorWindowMs = 0L;
    }

    private final Map<UUID, AuraState> states = new ConcurrentHashMap<>();
    private final Map<UUID, AuraTrainSession> crystalTrainSessions = new ConcurrentHashMap<>();
    private final Map<UUID, AuraTrainSession> anchorTrainSessions = new ConcurrentHashMap<>();

    public void startTraining(UUID uuid, String kind, String label) {
        String sessionId = uuid.toString().substring(0, 8) + "_" + System.currentTimeMillis();
        if ("crystal".equals(kind)) {
            crystalTrainSessions.put(uuid, new AuraTrainSession(sessionId, "crystal", label));
        } else if ("anchor".equals(kind)) {
            anchorTrainSessions.put(uuid, new AuraTrainSession(sessionId, "anchor", label));
        }
    }

    public void startTrainingAllLegit(UUID uuid) {
        long ts = System.currentTimeMillis();
        String base = uuid.toString().substring(0, 8) + "_" + ts;
        crystalTrainSessions.put(uuid, new AuraTrainSession(base, "crystal", "legit"));
        anchorTrainSessions.put(uuid, new AuraTrainSession(base, "anchor", "legit"));
    }

    public int stopTraining(UUID uuid, WardlyCloudClient cloudClient) {
        int total = 0;
        AuraTrainSession c = crystalTrainSessions.remove(uuid);
        if (c != null) total += c.finish(cloudClient);
        AuraTrainSession a = anchorTrainSessions.remove(uuid);
        if (a != null) total += a.finish(cloudClient);
        return total;
    }

    public boolean isTraining(UUID uuid) {
        return crystalTrainSessions.containsKey(uuid) || anchorTrainSessions.containsKey(uuid);
    }

    public int getActiveTrainCount() {
        return crystalTrainSessions.size() + anchorTrainSessions.size();
    }

    public void removePlayer(UUID uuid) {
        if (uuid == null) return;
        states.remove(uuid);
        crystalTrainSessions.remove(uuid);
        anchorTrainSessions.remove(uuid);
    }

    public void handleTeleportOrRespawn(UUID uuid) {
        if (uuid == null) return;
        AuraState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.hasLastRot = false;
            java.util.Arrays.fill(st.recentDyaw, 0f);
            java.util.Arrays.fill(st.recentDpitch, 0f);
            st.recentIdx = 0;
            st.crystalPlaceMs = 0L;
            st.anchorPlaceMs = 0L;
            st.anchorHasPos = false;
            st.anchorCharged = false;
            st.pending.clear();
            st.crystalWindow.clear();
            st.anchorWindow.clear();
        }
    }

    public void onHotbarSwap(UUID uuid, long nowMs) {
        if (uuid == null) return;
        AuraState st = states.computeIfAbsent(uuid, k -> new AuraState());
        synchronized (st) {
            st.lastSwapMs = nowMs;
            if (st.crystalPlaceMs > 0L && (nowMs - st.crystalPlaceMs) <= ACTION_TIMEOUT_MS) {
                st.crystalSwaps++;
            }
            if (st.anchorPlaceMs > 0L && (nowMs - st.anchorPlaceMs) <= ACTION_TIMEOUT_MS) {
                st.anchorSwaps++;
            }
            for (PendingFinalize pf : st.pending) {
                if (pf.postSwapMs < 0.0) {
                    pf.postSwapMs = Math.max(0.0, (double) (nowMs - pf.actionMs));
                }
            }
        }
    }

    public void onSwing(UUID uuid, long nowMs) {
        if (uuid == null) return;
        AuraState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            if (st.crystalPlaceMs > 0L && (nowMs - st.crystalPlaceMs) <= ACTION_TIMEOUT_MS) {
                st.crystalSwings++;
            }
            if (st.anchorPlaceMs > 0L && (nowMs - st.anchorPlaceMs) <= ACTION_TIMEOUT_MS) {
                st.anchorSwings++;
            }
        }
    }

    public void onBlockPlace(
            UUID uuid,
            GrimPlayer grimPlayer,
            Vector3i blockPos,
            BlockFace face,
            InteractionHand hand,
            long nowMs
    ) {
        if (uuid == null || grimPlayer == null || blockPos == null || face == BlockFace.OTHER) return;
        var itemStack = grimPlayer.inventory.getItemInHand(hand);
        ItemType itemType = itemStack != null ? itemStack.getType() : null;
        StateType clickedBlock = grimPlayer.compensatedWorld.getBlock(blockPos).getType();

        AuraState st = states.computeIfAbsent(uuid, k -> new AuraState());
        synchronized (st) {
            float curYaw = grimPlayer.yaw;
            float curPitch = grimPlayer.pitch;
            double targetX = blockPos.getX() + 0.5;
            double targetY = blockPos.getY() + 0.5;
            double targetZ = blockPos.getZ() + 0.5;
            double angle = computeAngle3d(st.px, st.py + 1.62, st.pz, curYaw, curPitch, targetX, targetY, targetZ);

            // 1) Crystal placement on obsidian or bedrock
            if (itemType == ItemTypes.END_CRYSTAL
                    && (clickedBlock == StateTypes.OBSIDIAN || clickedBlock == StateTypes.BEDROCK)) {
                st.crystalPlaceMs = nowMs;
                st.crystalSwapToPlaceMs = st.lastSwapMs > 0L && (nowMs - st.lastSwapMs) <= ACTION_TIMEOUT_MS
                        ? (double) (nowMs - st.lastSwapMs) : -1.0;
                st.crystalPlaceAngle = angle;
                st.crystalSwaps = 0;
                st.crystalSwings = 0;
                return;
            }

            // 2) Anchor interaction (charge with glowstone OR explode with non-glowstone)
            if (clickedBlock == StateTypes.RESPAWN_ANCHOR) {
                if (itemType == ItemTypes.GLOWSTONE) {
                    st.anchorChargeMs = nowMs;
                    st.anchorChargeAngle = angle;
                    st.anchorPlaceToChargeMs = st.anchorPlaceMs > 0L && (nowMs - st.anchorPlaceMs) <= ACTION_TIMEOUT_MS
                            ? (double) (nowMs - st.anchorPlaceMs) : -1.0;
                    st.anchorCharged = true;
                    st.anchorHasPos = true;
                    st.anchorX = blockPos.getX();
                    st.anchorY = blockPos.getY();
                    st.anchorZ = blockPos.getZ();
                    return;
                }

                // Explode charged anchor (clicking respawn anchor with non-glowstone item)
                if (st.anchorCharged || (st.anchorHasPos
                        && st.anchorX == blockPos.getX()
                        && st.anchorY == blockPos.getY()
                        && st.anchorZ == blockPos.getZ())) {
                    double chargeToExplode = st.anchorChargeMs > 0L && (nowMs - st.anchorChargeMs) <= ACTION_TIMEOUT_MS
                            ? (double) (nowMs - st.anchorChargeMs) : -1.0;
                    double cycleGap = st.lastAnchorCycleMs > 0L
                            ? Math.min(MAX_CYCLE_GAP_MS, (double) (nowMs - st.lastAnchorCycleMs)) : -1.0;
                    st.lastAnchorCycleMs = nowMs;
                    double dist = dist3d(st.px, st.py + 1.62, st.pz, targetX, targetY, targetZ);

                    float[] preDy = snapshotRing(st.recentDyaw, st.recentIdx);
                    float[] preDp = snapshotRing(st.recentDpitch, st.recentIdx);
                    st.pending.add(new PendingFinalize(
                            "anchor", ++st.tickCounter, nowMs,
                            st.anchorSwapToPlaceMs,
                            st.anchorPlaceToChargeMs,
                            chargeToExplode,
                            cycleGap,
                            st.anchorSwaps,
                            st.anchorSwings,
                            st.anchorPlaceAngle,
                            st.anchorChargeAngle,
                            angle,
                            dist,
                            preDy, preDp
                    ));

                    st.anchorPlaceMs = 0L;
                    st.anchorChargeMs = 0L;
                    st.anchorCharged = false;
                    st.anchorHasPos = false;
                    st.anchorSwaps = 0;
                    st.anchorSwings = 0;
                    return;
                }
            }

            // 3) Anchor placement
            if (itemType == ItemTypes.RESPAWN_ANCHOR) {
                int placedX = blockPos.getX() + face.getModX();
                int placedY = blockPos.getY() + face.getModY();
                int placedZ = blockPos.getZ() + face.getModZ();
                st.anchorPlaceMs = nowMs;
                st.anchorChargeMs = 0L;
                st.anchorHasPos = true;
                st.anchorCharged = false;
                st.anchorX = placedX;
                st.anchorY = placedY;
                st.anchorZ = placedZ;
                st.anchorSwapToPlaceMs = st.lastSwapMs > 0L && (nowMs - st.lastSwapMs) <= ACTION_TIMEOUT_MS
                        ? (double) (nowMs - st.lastSwapMs) : -1.0;
                st.anchorPlaceToChargeMs = -1.0;
                double placedAngle = computeAngle3d(
                        st.px, st.py + 1.62, st.pz, curYaw, curPitch,
                        placedX + 0.5, placedY + 0.5, placedZ + 0.5
                );
                st.anchorPlaceAngle = placedAngle;
                st.anchorChargeAngle = placedAngle;
                st.anchorSwaps = 0;
                st.anchorSwings = 0;
            }
        }
    }

    public void onAttackCrystal(UUID uuid, float yaw, float pitch, double cx, double cy, double cz, long nowMs) {
        if (uuid == null) return;
        AuraState st = states.computeIfAbsent(uuid, k -> new AuraState());
        synchronized (st) {
            boolean recentPlace = st.crystalPlaceMs > 0L && (nowMs - st.crystalPlaceMs) <= ACTION_TIMEOUT_MS;
            double placeToBreak = recentPlace ? (double) (nowMs - st.crystalPlaceMs) : -1.0;
            double swapToPlace = recentPlace ? st.crystalSwapToPlaceMs : -1.0;
            double angleBreak = computeAngle3d(st.px, st.py + 1.62, st.pz, yaw, pitch, cx, cy + 1.0, cz);
            double anglePlace = recentPlace ? st.crystalPlaceAngle : angleBreak;
            double dist = dist3d(st.px, st.py + 1.62, st.pz, cx, cy + 1.0, cz);
            double cycleGap = st.lastCrystalCycleMs > 0L
                    ? Math.min(MAX_CYCLE_GAP_MS, (double) (nowMs - st.lastCrystalCycleMs)) : -1.0;
            st.lastCrystalCycleMs = nowMs;

            float[] preDy = snapshotRing(st.recentDyaw, st.recentIdx);
            float[] preDp = snapshotRing(st.recentDpitch, st.recentIdx);

            st.pending.add(new PendingFinalize(
                    "crystal", ++st.tickCounter, nowMs,
                    swapToPlace,
                    placeToBreak,
                    -1.0,
                    cycleGap,
                    recentPlace ? st.crystalSwaps : 0,
                    recentPlace ? st.crystalSwings : 0,
                    anglePlace,
                    angleBreak,
                    0.0,
                    dist,
                    preDy, preDp
            ));

            st.crystalPlaceMs = 0L;
            st.crystalSwaps = 0;
            st.crystalSwings = 0;
        }
    }

    public void onFlyingTick(
            UUID uuid,
            String playerName,
            float yaw,
            float pitch,
            double px,
            double py,
            double pz,
            boolean isTeleport,
            WardlyCloudClient cloudClient
    ) {
        AuraState st = states.get(uuid);
        if (st == null) {
            st = states.computeIfAbsent(uuid, k -> new AuraState());
        }

        List<AuraEvent> completed = null;
        synchronized (st) {
            st.px = px;
            st.py = py;
            st.pz = pz;
            if (!st.hasLastRot || isTeleport) {
                st.lastYaw = yaw;
                st.lastPitch = pitch;
                st.hasLastRot = true;
                return;
            }

            float dYaw = wrapDegrees(yaw - st.lastYaw);
            float dPitch = pitch - st.lastPitch;
            st.lastYaw = yaw;
            st.lastPitch = pitch;

            if (Math.abs(dYaw) <= 100.0f && Math.abs(dPitch) <= 90.0f) {
                st.recentDyaw[st.recentIdx] = dYaw;
                st.recentDpitch[st.recentIdx] = dPitch;
                st.recentIdx = (st.recentIdx + 1) % PRE_ROT_TICKS;
            }

            if (!st.pending.isEmpty()) {
                for (int i = st.pending.size() - 1; i >= 0; i--) {
                    PendingFinalize pf = st.pending.get(i);
                    if (pf.filled < ROT_SAMPLE_LEN) {
                        pf.rawDyaw[pf.filled] = dYaw;
                        pf.rawDpitch[pf.filled] = dPitch;
                        pf.filled++;
                    }
                    if (pf.filled >= ROT_SAMPLE_LEN) {
                        st.pending.remove(i);
                        if (completed == null) completed = new ArrayList<>(2);
                        completed.add(pf.build());
                    }
                }
            }
        }

        if (completed == null) return;

        for (AuraEvent ev : completed) {
            AuraTrainSession trainSession = "crystal".equals(ev.kind())
                    ? crystalTrainSessions.get(uuid)
                    : anchorTrainSessions.get(uuid);
            if (trainSession != null) {
                trainSession.addAndFlush(ev, cloudClient);
                continue;
            }

            List<AuraEvent> windowToSend = null;
            long nowMs = System.currentTimeMillis();
            synchronized (st) {
                if ("crystal".equals(ev.kind())) {
                    if (st.lastCrystalWindowMs > 0L && (nowMs - st.lastCrystalWindowMs) > 15_000L) {
                        st.crystalWindow.clear();
                    }
                    st.lastCrystalWindowMs = nowMs;
                    st.crystalWindow.addLast(ev);
                    while (st.crystalWindow.size() > CRYSTAL_WINDOW) {
                        st.crystalWindow.removeFirst();
                    }
                    if (st.crystalWindow.size() >= CRYSTAL_WINDOW) {
                        windowToSend = new ArrayList<>(st.crystalWindow);
                    }
                } else if ("anchor".equals(ev.kind())) {
                    if (st.lastAnchorWindowMs > 0L && (nowMs - st.lastAnchorWindowMs) > 15_000L) {
                        st.anchorWindow.clear();
                    }
                    st.lastAnchorWindowMs = nowMs;
                    st.anchorWindow.addLast(ev);
                    while (st.anchorWindow.size() > ANCHOR_WINDOW) {
                        st.anchorWindow.removeFirst();
                    }
                    if (st.anchorWindow.size() >= ANCHOR_WINDOW) {
                        windowToSend = new ArrayList<>(st.anchorWindow);
                    }
                }
            }

            if (windowToSend != null) {
                cloudClient.sendAuraWindow(uuid, playerName, ev.kind(), windowToSend);
            }
        }
    }

    private static float[] snapshotRing(float[] ring, int head) {
        float[] out = new float[ring.length];
        for (int i = 0; i < ring.length; i++) {
            out[i] = ring[(head + i) % ring.length];
        }
        return out;
    }

    private static double dist3d(double x1, double y1, double z1, double x2, double y2, double z2) {
        double dx = x2 - x1;
        double dy = y2 - y1;
        double dz = z2 - z1;
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static double computeAngle3d(
            double ex, double ey, double ez, float yaw, float pitch,
            double tx, double ty, double tz
    ) {
        double dx = tx - ex;
        double dy = ty - ey;
        double dz = tz - ez;
        double norm = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (norm < 1e-6) return 0.0;
        double yr = Math.toRadians(yaw);
        double pr = Math.toRadians(pitch);
        double cosP = Math.cos(pr);
        double lx = -Math.sin(yr) * cosP;
        double ly = -Math.sin(pr);
        double lz = Math.cos(yr) * cosP;
        double dot = Math.max(-1.0, Math.min(1.0, (lx * dx + ly * dy + lz * dz) / norm));
        return Math.toDegrees(Math.acos(dot));
    }

    private static float wrapDegrees(float value) {
        float v = value % 360.0f;
        if (v >= 180.0f) v -= 360.0f;
        if (v < -180.0f) v += 360.0f;
        return v;
    }
}
