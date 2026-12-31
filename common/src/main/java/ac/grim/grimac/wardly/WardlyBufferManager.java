package ac.grim.grimac.wardly;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * VL-style rolling detection buffer.
 * Each flag adds buffer points (default +1), and `decay-amount` (default 1) decays
 * every `decay-interval-seconds` (default 60s) so buffer is never permanent.
 */
public final class WardlyBufferManager {

    public static final WardlyBufferManager INSTANCE = new WardlyBufferManager();

    private static final class BufferEntry {
        int value;
        long lastDecayMs;
        String lastCheck = "ML.Combat";
    }

    private final Map<UUID, BufferEntry> entries = new ConcurrentHashMap<>();

    private WardlyBufferManager() {}

    public int addBuffer(UUID uuid, int delta, String check) {
        if (uuid == null || !WardlyConfig.INSTANCE.isBufferEnabled()) return 0;
        long now = System.currentTimeMillis();
        int maxBuf = WardlyConfig.INSTANCE.getBufferMax();
        BufferEntry entry = entries.computeIfAbsent(uuid, k -> {
            BufferEntry e = new BufferEntry();
            e.lastDecayMs = now;
            return e;
        });
        synchronized (entry) {
            applyDecayLocked(entry, now);
            entry.value = Math.min(maxBuf, Math.max(0, entry.value + delta));
            if (check != null && !check.isEmpty()) {
                entry.lastCheck = check;
            }
            return entry.value;
        }
    }

    public int getBuffer(UUID uuid) {
        if (uuid == null || !WardlyConfig.INSTANCE.isBufferEnabled()) return 0;
        BufferEntry entry = entries.get(uuid);
        if (entry == null) return 0;
        long now = System.currentTimeMillis();
        synchronized (entry) {
            applyDecayLocked(entry, now);
            if (entry.value <= 0) {
                entries.remove(uuid, entry);
                return 0;
            }
            return entry.value;
        }
    }

    public String getLastCheck(UUID uuid) {
        BufferEntry entry = uuid != null ? entries.get(uuid) : null;
        if (entry == null) return "ML.Combat";
        synchronized (entry) {
            return entry.lastCheck;
        }
    }

    public void resetBuffer(UUID uuid) {
        if (uuid != null) {
            entries.remove(uuid);
        }
    }

    public void removePlayer(UUID uuid) {
        resetBuffer(uuid);
    }

    /** Returns outgoing damage reduction percent [0..maxPercent] for the given buffer. */
    public double getDamageReducePercent(int buffer) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        if (!cfg.isPunishmentsEnabled() || !cfg.isDamageReduceEnabled()) return 0.0;
        int threshold = cfg.getDamageReduceBuffer();
        if (buffer < threshold) return 0.0;
        double pct = cfg.getDamageReducePercent() + (buffer - threshold) * cfg.getDamageReduceScalePerBuffer();
        return Math.min(cfg.getDamageReduceMaxPercent(), Math.max(0.0, pct));
    }

    /** Returns incoming damage increase percent [0..maxPercent] for the given buffer. */
    public double getDamageIncreasePercent(int buffer) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        if (!cfg.isPunishmentsEnabled() || !cfg.isDamageIncreaseEnabled()) return 0.0;
        int threshold = cfg.getDamageIncreaseBuffer();
        if (buffer < threshold) return 0.0;
        double pct = cfg.getDamageIncreasePercent() + (buffer - threshold) * cfg.getDamageIncreaseScalePerBuffer();
        return Math.min(cfg.getDamageIncreaseMaxPercent(), Math.max(0.0, pct));
    }

    public boolean shouldLagMitigate(int buffer) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        return cfg.isPunishmentsEnabled()
                && cfg.isLagMitigationEnabled()
                && buffer >= cfg.getLagMitigationBuffer();
    }

    public boolean shouldBan(int buffer) {
        WardlyConfig cfg = WardlyConfig.INSTANCE;
        return cfg.isPunishmentsEnabled()
                && cfg.isBanEnabled()
                && buffer >= cfg.getBanBuffer();
    }

    private void applyDecayLocked(BufferEntry entry, long nowMs) {
        if (entry.value <= 0) {
            entry.lastDecayMs = nowMs;
            return;
        }
        long intervalMs = WardlyConfig.INSTANCE.getBufferDecayIntervalMs();
        long elapsed = nowMs - entry.lastDecayMs;
        if (elapsed < intervalMs) return;

        long steps = elapsed / intervalMs;
        int decayAmt = WardlyConfig.INSTANCE.getBufferDecayAmount();
        long totalDecay = steps * decayAmt;
        if (totalDecay >= entry.value) {
            entry.value = 0;
            entry.lastDecayMs = nowMs;
        } else {
            entry.value -= (int) totalDecay;
            entry.lastDecayMs += steps * intervalMs;
        }
    }
}
