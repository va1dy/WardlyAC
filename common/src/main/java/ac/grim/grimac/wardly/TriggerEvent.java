package ac.grim.grimac.wardly;

import java.util.Locale;

/**
 * Thin raw per-attack record for TriggerBot ML detection (timing, crosshair entry, crit state).
 * Intentionally excludes camera rotation speed / GCD so manual-aim TriggerBots are detected cleanly.
 */
public record TriggerEvent(
        long tick,
        double attackDtMs,
        int entryDelayTicks,
        double angleOnAttack,
        double anglePrev1,
        double anglePrev2,
        int swingsSincePrev,
        double dist,
        int onGround,
        double vy
) {
    public String toJson() {
        return String.format(
                Locale.US,
                "{\"tick\":%d,\"attack_dt_ms\":%.2f,\"entry_delay_ticks\":%d," +
                        "\"angle_on_attack\":%.3f,\"angle_prev1\":%.3f,\"angle_prev2\":%.3f," +
                        "\"swings_since_prev\":%d,\"dist\":%.3f,\"on_ground\":%d,\"vy\":%.4f}",
                tick, attackDtMs, entryDelayTicks,
                angleOnAttack, anglePrev1, anglePrev2,
                swingsSincePrev, dist, onGround, vy
        );
    }
}
