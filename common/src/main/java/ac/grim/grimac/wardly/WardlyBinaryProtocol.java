package ac.grim.grimac.wardly;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * Compact big-endian binary WebSocket frame encoder for thin-client streaming.
 * Mirrors server/src/protocol.ts 1:1 (v2: 49 bytes per combat tick vs ~250 bytes JSON).
 */
public final class WardlyBinaryProtocol {

    public static final byte PROTO_VERSION = 2;
    public static final byte MSG_COMBAT_TICKS = 0x01;
    public static final byte MSG_COMBAT_RESET = 0x02;

    public static final int FLAG_HAS_TARGET = 1 << 0;
    public static final int FLAG_IS_SWING = 1 << 1;
    public static final int FLAG_IS_ATTACK = 1 << 2;
    public static final int FLAG_ON_GROUND = 1 << 3;
    public static final int FLAG_TELEPORT_BREAK = 1 << 4;
    public static final int FLAG_TARGET_SWITCHED = 1 << 5;
    public static final int FLAG_PLAYER_HURT = 1 << 6;
    public static final int FLAG_NON_STANDARD_PHYSICS = 1 << 7;

    public static final byte RESET_DISCONNECT = 0;
    public static final byte RESET_TELEPORT = 1;
    public static final byte RESET_COMBAT_END = 2;

    public static final int TICK_BYTES = 49;
    private static final double PDELTA_SCALE = 4096.0;
    private static final short PDELTA_SENTINEL = Short.MIN_VALUE;
    private static final int MAX_NAME_BYTES = 64;

    private WardlyBinaryProtocol() {}

    public static ByteBuffer encodeCombatTicks(
            UUID uuid,
            String playerName,
            int targetEntityId,
            List<CombatTick> ticks
    ) {
        byte[] nameRaw = (playerName != null ? playerName : "unknown").getBytes(StandardCharsets.UTF_8);
        int nameLen = Math.min(nameRaw.length, MAX_NAME_BYTES);
        int count = Math.min(ticks.size(), 64);

        ByteBuffer buf = ByteBuffer.allocate(19 + nameLen + 6 + count * TICK_BYTES)
                .order(ByteOrder.BIG_ENDIAN);

        buf.put(PROTO_VERSION);
        buf.put(MSG_COMBAT_TICKS);
        buf.putLong(uuid.getMostSignificantBits());
        buf.putLong(uuid.getLeastSignificantBits());
        buf.put((byte) nameLen);
        buf.put(nameRaw, 0, nameLen);
        buf.putInt(targetEntityId);
        buf.putShort((short) count);

        double carryX = 0.0, carryY = 0.0, carryZ = 0.0;
        for (int i = 0; i < count; i++) {
            CombatTick t = ticks.get(i);
            float dx = (float) (t.tx() - t.px());
            float dy = (float) (t.ty() - t.py());
            float dz = (float) (t.tz() - t.pz());

            int eyeMm = clampU16((int) Math.round(t.eyeHeight() * 1000.0));
            int tgtHMm = clampU16((int) Math.round(t.targetHeight() * 1000.0));
            int tgtHwMm = clampU16((int) Math.round(t.targetHalfWidth() * 1000.0));

            int flags = 0;
            if (t.hasTarget() != 0) flags |= FLAG_HAS_TARGET;
            if (t.isSwing() != 0) flags |= FLAG_IS_SWING;
            if (t.isAttack() != 0) flags |= FLAG_IS_ATTACK;
            if (t.onGround() != 0) flags |= FLAG_ON_GROUND;
            if (t.isTeleportBreak() != 0) flags |= FLAG_TELEPORT_BREAK;
            if (t.targetSwitched() != 0) flags |= FLAG_TARGET_SWITCHED;
            if (t.playerHurt() != 0) flags |= FLAG_PLAYER_HURT;
            if (t.nonStandardPhysics() != 0) flags |= FLAG_NON_STANDARD_PHYSICS;

            if (t.isTeleportBreak() != 0 || t.targetSwitched() != 0) {
                carryX = 0.0;
                carryY = 0.0;
                carryZ = 0.0;
            }

            double pdx = t.playerDx();
            double pdy = t.playerDy();
            double pdz = t.playerDz();
            short qx = quantizeDelta(pdx, carryX);
            carryX = nextCarry(pdx, carryX, qx);
            short qy = quantizeDelta(pdy, carryY);
            carryY = nextCarry(pdy, carryY, qy);
            short qz = quantizeDelta(pdz, carryZ);
            carryZ = nextCarry(pdz, carryZ, qz);

            int ping = clampU16(t.ping());
            int dtMs = clampU16((int) Math.min(65535L, Math.max(0L, t.attackDtNs() / 1_000_000L)));

            buf.putInt((int) t.tick());
            buf.putFloat(t.yaw());
            buf.putFloat(t.pitch());
            buf.putFloat(t.deltaYaw());
            buf.putFloat(t.deltaPitch());
            buf.putFloat(dx);
            buf.putFloat(dy);
            buf.putFloat(dz);
            buf.putShort((short) eyeMm);
            buf.putShort((short) tgtHMm);
            buf.putShort((short) tgtHwMm);
            buf.put((byte) flags);
            buf.putShort((short) ping);
            buf.putShort((short) dtMs);
            buf.putShort(qx);
            buf.putShort(qy);
            buf.putShort(qz);
        }

        buf.flip();
        return buf;
    }

    public static ByteBuffer encodeCombatReset(UUID uuid, byte reason) {
        ByteBuffer buf = ByteBuffer.allocate(19).order(ByteOrder.BIG_ENDIAN);
        buf.put(PROTO_VERSION);
        buf.put(MSG_COMBAT_RESET);
        buf.putLong(uuid.getMostSignificantBits());
        buf.putLong(uuid.getLeastSignificantBits());
        buf.put(reason);
        buf.flip();
        return buf;
    }

    private static short quantizeDelta(double rawDelta, double carry) {
        if (!Double.isFinite(rawDelta) || Math.abs(rawDelta) > 7.99) {
            return PDELTA_SENTINEL;
        }
        long q = Math.round((rawDelta + carry) * PDELTA_SCALE);
        if (q < -32767L || q > 32767L) {
            return PDELTA_SENTINEL;
        }
        return (short) q;
    }

    private static double nextCarry(double rawDelta, double prevCarry, short q) {
        if (q == PDELTA_SENTINEL) return 0.0;
        return (rawDelta + prevCarry) - (q / PDELTA_SCALE);
    }

    private static int clampU16(int v) {
        return v < 0 ? 0 : Math.min(65535, v);
    }
}
