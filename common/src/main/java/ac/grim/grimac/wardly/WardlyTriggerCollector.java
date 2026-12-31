package ac.grim.grimac.wardly;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin raw-event collector for ML.TriggerBot (no rotation features, no ML math/thresholds).
 * Tracks per-attack cooldown timing, crosshair-entry delay, air-swings, and falling crit state.
 */
public class WardlyTriggerCollector {

    public static final int TRIGGER_WINDOW = 6;
    private static final double ON_TARGET_ANGLE_DEG = 14.0;
    private static final double MAX_ATTACK_DT_MS = 3500.0;
    private static final int MAX_ENTRY_DELAY_TICKS = 20;

    private static final class TriggerTrainSession {
        final String sessionId;
        final String label; // "legit" or "cheat"
        final List<TriggerEvent> batch = new ArrayList<>();

        TriggerTrainSession(String sessionId, String label) {
            this.sessionId = sessionId;
            this.label = label;
        }

        synchronized void addAndFlush(TriggerEvent ev, WardlyCloudClient cloudClient) {
            batch.add(ev);
            if (batch.size() >= 6) {
                cloudClient.sendTriggerTrainBatch(sessionId, label, new ArrayList<>(batch));
                batch.clear();
            }
        }

        synchronized int finish(WardlyCloudClient cloudClient) {
            int count = batch.size();
            if (count > 0) {
                cloudClient.sendTriggerTrainBatch(sessionId, label, new ArrayList<>(batch));
                batch.clear();
            }
            return count;
        }
    }

    private static final class TriggerState {
        long tickCounter = 0L;
        int onTargetTicks = 0;
        double anglePrev1 = 45.0;
        double anglePrev2 = 45.0;
        double prevPy = 0.0;
        boolean hasPrevPy = false;
        int swingsSincePrev = 0;
        final Deque<TriggerEvent> window = new ArrayDeque<>();
    }

    private final Map<UUID, TriggerState> states = new ConcurrentHashMap<>();
    private final Map<UUID, TriggerTrainSession> trainSessions = new ConcurrentHashMap<>();

    public void startTraining(UUID uuid, String label) {
        String sessionId = uuid.toString().substring(0, 8) + "_" + System.currentTimeMillis();
        trainSessions.put(uuid, new TriggerTrainSession(sessionId, label));
    }

    public int stopTraining(UUID uuid, WardlyCloudClient cloudClient) {
        TriggerTrainSession s = trainSessions.remove(uuid);
        return s != null ? s.finish(cloudClient) : 0;
    }

    public boolean isTraining(UUID uuid) {
        return trainSessions.containsKey(uuid);
    }

    public int getActiveTrainCount() {
        return trainSessions.size();
    }

    public void removePlayer(UUID uuid) {
        if (uuid == null) return;
        states.remove(uuid);
        trainSessions.remove(uuid);
    }

    public void resetCombat(UUID uuid) {
        if (uuid == null) return;
        TriggerState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.onTargetTicks = 0;
            st.swingsSincePrev = 0;
            st.hasPrevPy = false;
            st.prevPy = 0.0;
            st.anglePrev1 = 45.0;
            st.anglePrev2 = 45.0;
            st.window.clear();
        }
    }

    public void onSwing(UUID uuid) {
        if (uuid == null) return;
        TriggerState st = states.get(uuid);
        if (st == null) return;
        synchronized (st) {
            st.swingsSincePrev++;
        }
    }

    /**
     * Called once per clean melee combat tick from WardlyMLManager with already-resolved target coords.
     */
    public void onCombatTick(
            UUID uuid,
            String playerName,
            float yaw,
            float pitch,
            double px,
            double py,
            double pz,
            double eyeHeight,
            double tx,
            double ty,
            double tz,
            double targetHeight,
            double dist,
            boolean onGround,
            boolean isAttackNow,
            long attackDtNs,
            WardlyCloudClient cloudClient
    ) {
        TriggerState st = states.computeIfAbsent(uuid, k -> new TriggerState());
        double resolvedEyeH = (eyeHeight > 0.1 && !Double.isNaN(eyeHeight)) ? eyeHeight : 1.62;
        double angle3d = computeAngle3d(px, py + resolvedEyeH, pz, yaw, pitch, tx, ty + targetHeight * 0.55, tz);
        // Distance-aware hitbox angular radius (~0.45 blocks half-width + margin, clamped [6.5, 14.0] deg)
        double onTargetDeg = Math.max(6.5, Math.min(ON_TARGET_ANGLE_DEG,
                Math.toDegrees(Math.atan2(0.45, Math.max(0.8, dist))) + 1.5));

        TriggerEvent emitted = null;
        List<TriggerEvent> windowToSend = null;

        synchronized (st) {
            double vy = st.hasPrevPy ? (py - st.prevPy) : 0.0;
            st.prevPy = py;
            st.hasPrevPy = true;

            if (isAttackNow) {
                double dtMs = attackDtNs > 0L
                        ? Math.min(MAX_ATTACK_DT_MS, attackDtNs / 1_000_000.0)
                        : -1.0;
                int entryDelay = angle3d <= onTargetDeg
                        ? Math.min(MAX_ENTRY_DELAY_TICKS, st.onTargetTicks)
                        : MAX_ENTRY_DELAY_TICKS;
                int swings = Math.max(1, st.swingsSincePrev);
                st.swingsSincePrev = 0;

                emitted = new TriggerEvent(
                        ++st.tickCounter,
                        dtMs,
                        entryDelay,
                        angle3d,
                        st.anglePrev1,
                        st.anglePrev2,
                        swings,
                        dist,
                        onGround ? 1 : 0,
                        vy
                );
            }

            // Update crosshair-on-target streak AFTER recording attack so entryDelay reflects pre-attack ticks on target
            if (angle3d <= onTargetDeg) {
                st.onTargetTicks = Math.min(MAX_ENTRY_DELAY_TICKS, st.onTargetTicks + 1);
            } else {
                st.onTargetTicks = 0;
            }
            st.anglePrev2 = st.anglePrev1;
            st.anglePrev1 = angle3d;

            if (emitted != null && !trainSessions.containsKey(uuid)) {
                st.window.addLast(emitted);
                while (st.window.size() > TRIGGER_WINDOW) {
                    st.window.removeFirst();
                }
                if (st.window.size() >= TRIGGER_WINDOW) {
                    windowToSend = new ArrayList<>(st.window);
                }
            }
        }

        if (emitted == null) return;

        TriggerTrainSession train = trainSessions.get(uuid);
        if (train != null) {
            train.addAndFlush(emitted, cloudClient);
            return;
        }
        if (windowToSend != null) {
            cloudClient.sendTriggerWindow(uuid, playerName, windowToSend);
        }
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
}
