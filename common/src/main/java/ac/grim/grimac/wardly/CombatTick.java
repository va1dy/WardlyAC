package ac.grim.grimac.wardly;

public record CombatTick(
        long tick,
        float yaw,
        float pitch,
        float deltaYaw,
        float deltaPitch,
        double px,
        double py,
        double pz,
        double tx,
        double ty,
        double tz,
        double dist,
        double angleDiff,
        double eyeHeight,
        double targetHeight,
        double targetHalfWidth,
        int hasTarget,
        int isSwing,
        int isAttack,
        int onGround,
        int isTeleportBreak,
        int ping,
        long attackDtNs,
        double playerDx,
        double playerDy,
        double playerDz,
        int targetSwitched,
        int playerHurt,
        int nonStandardPhysics
) {
    public CombatTick(
            long tick,
            float yaw, float pitch, float deltaYaw, float deltaPitch,
            double px, double py, double pz, double tx, double ty, double tz,
            double dist, double angleDiff,
            double eyeHeight, double targetHeight, double targetHalfWidth,
            int hasTarget, int isSwing, int isAttack, int onGround, int isTeleportBreak,
            int ping, long attackDtNs
    ) {
        this(tick, yaw, pitch, deltaYaw, deltaPitch, px, py, pz, tx, ty, tz,
                dist, angleDiff, eyeHeight, targetHeight, targetHalfWidth,
                hasTarget, isSwing, isAttack, onGround, isTeleportBreak, ping, attackDtNs,
                Double.NaN, Double.NaN, Double.NaN, 0, 0, 0);
    }
    private static double r6(double v) {
        return Math.round(v * 1_000_000.0) / 1_000_000.0;
    }

    private static double r4(double v) {
        return Math.round(v * 10_000.0) / 10_000.0;
    }

    private static double r3(double v) {
        return Math.round(v * 1_000.0) / 1_000.0;
    }

    public String toJson() {
        StringBuilder sb = new StringBuilder(260);
        sb.append("{\"tick\":").append(tick)
                .append(",\"yaw\":").append(r6(yaw))
                .append(",\"pitch\":").append(r6(pitch))
                .append(",\"delta_yaw\":").append(r6(deltaYaw))
                .append(",\"delta_pitch\":").append(r6(deltaPitch))
                .append(",\"px\":").append(r3(px))
                .append(",\"py\":").append(r3(py))
                .append(",\"pz\":").append(r3(pz))
                .append(",\"tx\":").append(r3(tx))
                .append(",\"ty\":").append(r3(ty))
                .append(",\"tz\":").append(r3(tz))
                .append(",\"dist\":").append(r4(dist))
                .append(",\"angle_diff\":").append(r4(angleDiff))
                .append(",\"eye_height\":").append(r3(eyeHeight))
                .append(",\"target_height\":").append(r3(targetHeight))
                .append(",\"target_half_width\":").append(r3(targetHalfWidth))
                .append(",\"has_target\":").append(hasTarget)
                .append(",\"is_swing\":").append(isSwing)
                .append(",\"is_attack\":").append(isAttack)
                .append(",\"on_ground\":").append(onGround)
                .append(",\"is_teleport_break\":").append(isTeleportBreak)
                .append(",\"ping\":").append(ping)
                .append(",\"attack_dt_ns\":").append(attackDtNs)
                .append('}');
        return sb.toString();
    }
}
