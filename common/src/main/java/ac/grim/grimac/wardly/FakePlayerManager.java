package ac.grim.grimac.wardly;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.player.GameMode;
import com.github.retrooper.packetevents.protocol.player.UserProfile;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoRemove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerPlayerInfoUpdate;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class FakePlayerManager {

    public enum BotMode {
        STATIC,
        STRAFE,
        PVP,
        FLY,
        SPHERE
    }

    public static class FakeBot {
        public final int entityId;
        public final UUID uuid;
        public final String name;
        public final UUID ownerUuid;
        public final BotMode mode;
        public volatile double originX, originY, originZ;
        public volatile double x, y, z;
        public volatile double vx = 0.0, vy = 0.0, vz = 0.0;
        public volatile float yaw, pitch;
        public volatile boolean onGround = true;

        // Legacy orbit state (STRAFE / SPHERE)
        public volatile double angle;
        public volatile double angularSpeed = 0.14;
        public volatile double radius = 2.4;
        public volatile double flyPhase = 0.0;

        // Realistic PvP / Creative-Fly AI steering state
        public volatile int strafeDir = 1; // -1 left, 0 none, +1 right
        public volatile int ticksUntilStrafeSwitch = 14;
        public volatile int ticksUntilJump = 12;
        public volatile double targetDist = 2.6;
        public volatile double targetHeightOffset = 0.0;
        public volatile int pauseTicks = 0;

        public FakeBot(
                int entityId, UUID uuid, String name, UUID ownerUuid,
                double x, double y, double z, BotMode mode, double initialAngle
        ) {
            this.entityId = entityId;
            this.uuid = uuid;
            this.name = name;
            this.ownerUuid = ownerUuid;
            this.originX = x;
            this.originY = y;
            this.originZ = z;
            this.x = x;
            this.y = y;
            this.z = z;
            this.mode = mode;
            this.angle = initialAngle;
        }
    }

    private final AtomicInteger nextEntityId = new AtomicInteger(900_000);
    private final Map<Integer, FakeBot> bots = new ConcurrentHashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "WardlyAC-FakePlayer");
        t.setDaemon(true);
        return t;
    });

    public FakePlayerManager() {
        scheduler.scheduleAtFixedRate(this::tickBots, 50, 50, TimeUnit.MILLISECONDS);
    }

    public FakeBot spawnFakePlayer(PlatformPlayer owner, boolean strafe) {
        return spawnFakePlayer(owner, strafe ? BotMode.STRAFE : BotMode.STATIC, 0.0);
    }

    public FakeBot spawnFakePlayer(PlatformPlayer owner, BotMode mode, double initialAngle) {
        int entityId = nextEntityId.incrementAndGet();
        UUID uuid = UUID.randomUUID();
        String name = "Bot_" + (entityId % 1000);
        double ox = owner.getLocation().getX();
        double oy = owner.getLocation().getY();
        double oz = owner.getLocation().getZ();

        double startX;
        double startZ;
        if (mode == BotMode.PVP || mode == BotMode.FLY) {
            // Spawn realistically in front of the player's look direction (~2.6 blocks away)
            double lookRad = Math.toRadians(owner.getLocation().getYaw()) + initialAngle;
            startX = ox - Math.sin(lookRad) * 2.6;
            startZ = oz + Math.cos(lookRad) * 2.6;
        } else if (mode == BotMode.STATIC) {
            startX = ox + 2.0;
            startZ = oz;
        } else {
            startX = ox + Math.cos(initialAngle) * 2.4;
            startZ = oz + Math.sin(initialAngle) * 2.4;
        }

        FakeBot bot = new FakeBot(entityId, uuid, name, owner.getUniqueId(), ox, oy, oz, mode, initialAngle);
        bot.x = startX;
        bot.y = oy;
        bot.z = startZ;
        bots.put(entityId, bot);

        UserProfile profile = new UserProfile(uuid, name);
        WrapperPlayServerPlayerInfoUpdate.PlayerInfo info = new WrapperPlayServerPlayerInfoUpdate.PlayerInfo(
                profile, true, 18, GameMode.SURVIVAL, null, null
        );
        WrapperPlayServerPlayerInfoUpdate infoPacket = new WrapperPlayServerPlayerInfoUpdate(
                EnumSet.of(
                        WrapperPlayServerPlayerInfoUpdate.Action.ADD_PLAYER,
                        WrapperPlayServerPlayerInfoUpdate.Action.UPDATE_LISTED
                ),
                List.of(info)
        );
        WrapperPlayServerSpawnEntity spawnPacket = new WrapperPlayServerSpawnEntity(
                entityId,
                Optional.of(uuid),
                EntityTypes.PLAYER,
                new Vector3d(bot.x, bot.y, bot.z),
                0f, 0f, 0f,
                0,
                Optional.empty()
        );

        for (PlatformPlayer p : GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), infoPacket);
            PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), spawnPacket);
        }
        return bot;
    }

    /** Applies realistic Minecraft knockback when a player hits a PVP or FLY bot. */
    public void applyKnockback(int entityId, float attackerYaw) {
        FakeBot bot = bots.get(entityId);
        if (bot == null || bot.mode == BotMode.STATIC || bot.mode == BotMode.STRAFE) return;

        double rad = Math.toRadians(attackerYaw);
        double kbX = -Math.sin(rad);
        double kbZ = Math.cos(rad);
        bot.vx = bot.vx * 0.5 + kbX * 0.38;
        bot.vz = bot.vz * 0.5 + kbZ * 0.38;
        if (bot.mode == BotMode.PVP && bot.onGround) {
            bot.vy = Math.min(0.40, bot.vy * 0.5 + 0.36);
            bot.onGround = false;
        } else if (bot.mode == BotMode.FLY) {
            bot.vy = bot.vy * 0.5 + 0.14;
        }
    }

    public int removeAll() {
        int count = bots.size();
        if (count == 0) return 0;

        int[] ids = bots.keySet().stream().mapToInt(Integer::intValue).toArray();
        List<UUID> uuids = bots.values().stream().map(b -> b.uuid).toList();
        bots.clear();

        WrapperPlayServerDestroyEntities destroy = new WrapperPlayServerDestroyEntities(ids);
        WrapperPlayServerPlayerInfoRemove infoRemove = new WrapperPlayServerPlayerInfoRemove(uuids);
        for (PlatformPlayer p : GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), destroy);
            PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), infoRemove);
        }
        return count;
    }

    public int removeByOwner(UUID ownerUuid) {
        if (ownerUuid == null || bots.isEmpty()) return 0;
        List<FakeBot> owned = bots.values().stream()
                .filter(b -> ownerUuid.equals(b.ownerUuid))
                .toList();
        if (owned.isEmpty()) return 0;

        int[] ids = new int[owned.size()];
        List<UUID> uuids = owned.stream().map(b -> b.uuid).toList();
        for (int i = 0; i < owned.size(); i++) {
            ids[i] = owned.get(i).entityId;
            bots.remove(owned.get(i).entityId);
        }

        WrapperPlayServerDestroyEntities destroy = new WrapperPlayServerDestroyEntities(ids);
        WrapperPlayServerPlayerInfoRemove infoRemove = new WrapperPlayServerPlayerInfoRemove(uuids);
        for (PlatformPlayer p : GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()) {
            PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), destroy);
            PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), infoRemove);
        }
        return owned.size();
    }

    public FakeBot getBot(int entityId) {
        return bots.get(entityId);
    }

    public int getActiveCount() {
        return bots.size();
    }

    private void tickBots() {
        if (bots.isEmpty()) return;
        ThreadLocalRandom rng = ThreadLocalRandom.current();

        for (FakeBot bot : bots.values()) {
            if (bot.mode == BotMode.STATIC) continue;

            var ownerGp = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(bot.ownerUuid);
            if (ownerGp != null) {
                bot.originX = ownerGp.x;
                bot.originY = ownerGp.y;
                bot.originZ = ownerGp.z;
            }

            if (bot.mode == BotMode.PVP) {
                tickRealisticPvpBot(bot, rng);
            } else if (bot.mode == BotMode.FLY) {
                tickCreativeFlyBot(bot, rng);
            } else if (bot.mode == BotMode.STRAFE) {
                bot.angle += 0.14;
                bot.x = bot.originX + Math.cos(bot.angle) * 2.2;
                bot.y = bot.originY;
                bot.z = bot.originZ + Math.sin(bot.angle) * 2.2;
                bot.yaw = (float) Math.toDegrees(Math.atan2(-Math.cos(bot.angle), Math.sin(bot.angle)));
                bot.onGround = true;
            } else if (bot.mode == BotMode.SPHERE) {
                if (--bot.ticksUntilStrafeSwitch <= 0) {
                    bot.ticksUntilStrafeSwitch = rng.nextInt(10, 28);
                    int dir = rng.nextBoolean() ? 1 : -1;
                    bot.angularSpeed = dir * rng.nextDouble(0.12, 0.28);
                    bot.radius = rng.nextDouble(1.8, 3.5);
                }
                bot.angle += bot.angularSpeed;
                bot.flyPhase += 0.11;
                double dy = 0.6 + Math.sin(bot.flyPhase) * 2.0;
                bot.x = bot.originX + Math.cos(bot.angle) * bot.radius;
                bot.y = bot.originY + dy;
                bot.z = bot.originZ + Math.sin(bot.angle) * bot.radius;
                bot.yaw = (float) Math.toDegrees(Math.atan2(bot.originX - bot.x, bot.originZ - bot.z));
                bot.onGround = false;
            }

            WrapperPlayServerEntityTeleport tp = new WrapperPlayServerEntityTeleport(
                    bot.entityId,
                    new Vector3d(bot.x, bot.y, bot.z),
                    bot.yaw,
                    0f,
                    bot.onGround
            );
            for (PlatformPlayer p : GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers()) {
                PacketEvents.getAPI().getPlayerManager().sendPacket(p.getNative(), tp);
            }
        }
    }

    /**
     * Exact Minecraft 1.21 ground/air acceleration, drag, sprint-jump, and W-tap PvP movement.
     */
    private void tickRealisticPvpBot(FakeBot bot, ThreadLocalRandom rng) {
        if (--bot.ticksUntilStrafeSwitch <= 0) {
            bot.ticksUntilStrafeSwitch = rng.nextInt(10, 32);
            int choice = rng.nextInt(10);
            bot.strafeDir = choice < 4 ? 1 : (choice < 8 ? -1 : 0);
            bot.targetDist = rng.nextDouble(2.15, 3.35);
            if (rng.nextDouble() < 0.12) {
                bot.pauseTicks = rng.nextInt(3, 8);
            }
        }

        double dxToOwner = bot.originX - bot.x;
        double dzToOwner = bot.originZ - bot.z;
        double horizDist = Math.sqrt(dxToOwner * dxToOwner + dzToOwner * dzToOwner);
        double dirX = horizDist > 1e-4 ? dxToOwner / horizDist : 0.0;
        double dirZ = horizDist > 1e-4 ? dzToOwner / horizDist : 1.0;

        // Perpendicular strafe vector
        double strafeX = -dirZ;
        double strafeZ = dirX;

        // Keep bot within arena radius (teleport smoothly back if knocked far away)
        if (horizDist > 6.5) {
            bot.x = bot.originX - dirX * 2.8;
            bot.z = bot.originZ - dirZ * 2.8;
            bot.vx = 0.0;
            bot.vz = 0.0;
        }

        double forwardInput = 0.0;
        double strafeInput = 0.0;
        if (bot.pauseTicks > 0) {
            bot.pauseTicks--;
        } else {
            if (horizDist > bot.targetDist + 0.35) forwardInput = 1.0;
            else if (horizDist < bot.targetDist - 0.55) forwardInput = -0.6;
            strafeInput = bot.strafeDir * 0.85;
        }

        // Normalize WASD vector like vanilla Minecraft
        double inputLen = Math.sqrt(forwardInput * forwardInput + strafeInput * strafeInput);
        boolean sprinting = forwardInput > 0.5;
        if (inputLen > 1e-4) {
            double wishX = (dirX * forwardInput + strafeX * strafeInput) / inputLen;
            double wishZ = (dirZ * forwardInput + strafeZ * strafeInput) / inputLen;
            double accel = bot.onGround ? (sprinting ? 0.1274 : 0.098) : (sprinting ? 0.026 : 0.02);
            bot.vx += wishX * accel;
            bot.vz += wishZ * accel;
        }

        // Natural jump + sprint-jump boost
        if (bot.onGround && --bot.ticksUntilJump <= 0) {
            bot.ticksUntilJump = rng.nextInt(14, 42);
            bot.vy = 0.42;
            bot.onGround = false;
            if (sprinting) {
                bot.vx += dirX * 0.18;
                bot.vz += dirZ * 0.18;
            }
        }

        // Integrate position
        bot.x += bot.vx;
        bot.y += bot.vy;
        bot.z += bot.vz;

        // Vanilla drag & gravity
        double drag = bot.onGround ? 0.546 : 0.91;
        bot.vx *= drag;
        bot.vz *= drag;
        if (!bot.onGround) {
            bot.vy = (bot.vy - 0.08) * 0.98;
            if (bot.y <= bot.originY) {
                bot.y = bot.originY;
                bot.vy = 0.0;
                bot.onGround = true;
            }
        } else {
            bot.y = bot.originY;
            bot.vy = 0.0;
        }

        bot.yaw = (float) Math.toDegrees(Math.atan2(bot.originX - bot.x, bot.originZ - bot.z));
    }

    /**
     * Realistic Minecraft Creative-Fly acceleration, 0.91 air drag, and smooth vertical inertia.
     */
    private void tickCreativeFlyBot(FakeBot bot, ThreadLocalRandom rng) {
        if (--bot.ticksUntilStrafeSwitch <= 0) {
            bot.ticksUntilStrafeSwitch = rng.nextInt(14, 34);
            bot.strafeDir = rng.nextBoolean() ? 1 : -1;
            bot.targetDist = rng.nextDouble(2.0, 3.4);
            bot.targetHeightOffset = rng.nextDouble(-0.4, 1.85);
        }

        double dx = bot.originX - bot.x;
        double dz = bot.originZ - bot.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        double dirX = horizDist > 1e-4 ? dx / horizDist : 0.0;
        double dirZ = horizDist > 1e-4 ? dz / horizDist : 1.0;

        if (horizDist > 7.0) {
            bot.x = bot.originX - dirX * 2.8;
            bot.z = bot.originZ - dirZ * 2.8;
            bot.vx = 0.0;
            bot.vz = 0.0;
        }

        double forward = 0.0;
        if (horizDist > bot.targetDist + 0.35) forward = 0.9;
        else if (horizDist < bot.targetDist - 0.45) forward = -0.6;
        double strafe = bot.strafeDir * 0.85;

        double wishX = dirX * forward + (-dirZ) * strafe;
        double wishZ = dirZ * forward + dirX * strafe;
        double wishLen = Math.sqrt(wishX * wishX + wishZ * wishZ);
        if (wishLen > 1e-4) {
            // Creative fly speed (~0.05-0.075 accel with 0.91 drag -> ~0.55 b/t max)
            bot.vx += (wishX / wishLen) * 0.048;
            bot.vz += (wishZ / wishLen) * 0.048;
        }

        double targetY = bot.originY + bot.targetHeightOffset;
        double dy = targetY - bot.y;
        if (Math.abs(dy) > 0.12) {
            bot.vy += Math.signum(dy) * 0.032;
        }

        bot.x += bot.vx;
        bot.y += bot.vy;
        bot.z += bot.vz;

        // Creative fly drag (0.91 horizontal, 0.85 vertical)
        bot.vx *= 0.91;
        bot.vy *= 0.85;
        bot.vz *= 0.91;
        bot.onGround = false;

        bot.yaw = (float) Math.toDegrees(Math.atan2(bot.originX - bot.x, bot.originZ - bot.z));
    }

    public void shutdown() {
        removeAll();
        scheduler.shutdownNow();
    }
}
