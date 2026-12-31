package ac.grim.grimac.wardly;

import java.util.Locale;

/**
 * Thin raw measurement record for a single Crystal or Anchor cycle.
 * Contains zero ML features or thresholds; feature extraction runs on the server.
 */
public record AuraEvent(
        String kind,
        long tick,
        double swapToPlaceMs,
        double step1ToStep2Ms,
        double step2ToStep3Ms,
        double postSwapMs,
        double cycleGapMs,
        int swapsCount,
        int swingsCount,
        double angle1,
        double angle2,
        double angle3,
        double dist,
        float[] rawDyaw,
        float[] rawDpitch
) {
    public String toJson() {
        StringBuilder sb = new StringBuilder(320);
        sb.append(String.format(
                Locale.US,
                "{\"tick\":%d,\"swap_to_place_ms\":%.2f,\"step1_to_step2_ms\":%.2f,\"step2_to_step3_ms\":%.2f," +
                        "\"post_swap_ms\":%.2f,\"cycle_gap_ms\":%.2f,\"swaps_count\":%d,\"swings_count\":%d," +
                        "\"angle1\":%.3f,\"angle2\":%.3f,\"angle3\":%.3f,\"dist\":%.3f,\"raw_dyaw\":[",
                tick, swapToPlaceMs, step1ToStep2Ms, step2ToStep3Ms,
                postSwapMs, cycleGapMs, swapsCount, swingsCount,
                angle1, angle2, angle3, dist
        ));
        for (int i = 0; i < rawDyaw.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.4f", rawDyaw[i]));
        }
        sb.append("],\"raw_dpitch\":[");
        for (int i = 0; i < rawDpitch.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.US, "%.4f", rawDpitch[i]));
        }
        sb.append("]}");
        return sb.toString();
    }
}
