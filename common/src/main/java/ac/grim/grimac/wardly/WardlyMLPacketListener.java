package ac.grim.grimac.wardly;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.player.GrimPlayer;
import ac.grim.grimac.utils.data.packetentity.PacketEntity;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerBlockPlacement;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;

import java.util.UUID;

public class WardlyMLPacketListener extends PacketListenerAbstract {

    public WardlyMLPacketListener() {
        super(PacketListenerPriority.LOW);
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getUser() == null || event.getUser().getUUID() == null) return;
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.RESPAWN
                || type == PacketType.Play.Server.JOIN_GAME) {
            WardlyMLManager.INSTANCE.handleRespawnOrWorldChange(event.getUser().getUUID());
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getUser() == null || event.getUser().getUUID() == null) return;
        UUID uuid = event.getUser().getUUID();
        String playerName = event.getUser().getName() != null ? event.getUser().getName() : uuid.toString();
        GrimPlayer grimPlayer = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(event.getUser());

        WardlyMLManager ml = WardlyMLManager.INSTANCE;
        WardlyAuraCollector aura = ml.getAuraCollector();
        WardlyMLManager.PlayerCombatState st = ml.getState(uuid);
        ml.bindEntityId(event.getUser().getEntityId(), st);

        var pType = event.getPacketType();
        if (pType == PacketType.Play.Client.TELEPORT_CONFIRM) {
            ml.handleTeleportConfirm(uuid);
            return;
        }

        if (pType == PacketType.Play.Client.HELD_ITEM_CHANGE) {
            aura.onHotbarSwap(uuid, System.currentTimeMillis());
            return;
        }

        if (pType == PacketType.Play.Client.PLAYER_BLOCK_PLACEMENT) {
            if (grimPlayer != null) {
                WrapperPlayClientPlayerBlockPlacement place = new WrapperPlayClientPlayerBlockPlacement(event);
                aura.onBlockPlace(
                        uuid,
                        grimPlayer,
                        place.getBlockPosition(),
                        place.getFace(),
                        place.getHand(),
                        System.currentTimeMillis()
                );
            }
            return;
        }

        if (pType == PacketType.Play.Client.ANIMATION) {
            long nowMs = System.currentTimeMillis();
            ml.onSwing(uuid, nowMs);
            aura.onSwing(uuid, nowMs);
            return;
        }

        if (pType == PacketType.Play.Client.INTERACT_ENTITY) {
            WrapperPlayClientInteractEntity interact = new WrapperPlayClientInteractEntity(event);
            if (interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                int entityId = interact.getEntityId();

                // Check if target is an End Crystal (routed to CrystalAura collector, NOT melee KillAura)
                if (grimPlayer != null) {
                    PacketEntity target = grimPlayer.compensatedEntities.getEntity(entityId);
                    if (target != null && target.getType() == EntityTypes.END_CRYSTAL) {
                        var box = target.getPossibleLocationBoxes();
                        double cx = (box.minX + box.maxX) * 0.5;
                        double cy = box.minY;
                        double cz = (box.minZ + box.maxZ) * 0.5;
                        aura.onAttackCrystal(uuid, grimPlayer.yaw, grimPlayer.pitch, cx, cy, cz, System.currentTimeMillis());
                        return;
                    }
                }

                double tx;
                double ty;
                double tz;
                synchronized (st) {
                    tx = st.tx;
                    ty = st.ty;
                    tz = st.tz;
                }
                double halfWidth = 0.3;
                double height = 1.8;
                boolean resolved = false;

                FakePlayerManager.FakeBot bot = ml.getFakePlayerManager().getBot(entityId);
                if (bot != null) {
                    tx = bot.x;
                    ty = bot.y;
                    tz = bot.z;
                    resolved = true;
                    float attackerYaw;
                    synchronized (st) {
                        attackerYaw = st.lastYaw;
                    }
                    ml.getFakePlayerManager().applyKnockback(entityId, attackerYaw);
                } else if (grimPlayer != null) {
                    PacketEntity target = grimPlayer.compensatedEntities.getEntity(entityId);
                    if (target != null) {
                        var box = target.getPossibleLocationBoxes();
                        tx = (box.minX + box.maxX) * 0.5;
                        ty = box.minY;
                        tz = (box.minZ + box.maxZ) * 0.5;
                        halfWidth = Math.max(0.3, (box.maxX - box.minX) * 0.5);
                        height = Math.max(0.5, box.maxY - box.minY);
                        resolved = true;
                    }
                }

                if (!resolved) {
                    WardlyMLManager.PlayerCombatState targetState = ml.getStateByEntityId(entityId);
                    if (targetState != null) {
                        tx = targetState.px;
                        ty = targetState.py;
                        tz = targetState.pz;
                        resolved = true;
                    }
                }

                if (resolved) {
                    ml.onAttack(uuid, playerName, entityId, tx, ty, tz, halfWidth, height, System.currentTimeMillis(), System.nanoTime());
                }
            }
            return;
        }

        if (WrapperPlayClientPlayerFlying.isFlying(pType)) {
            WrapperPlayClientPlayerFlying flying = new WrapperPlayClientPlayerFlying(event);
            double x;
            double y;
            double z;
            float yaw;
            float pitch;
            synchronized (st) {
                x = flying.hasPositionChanged() ? flying.getLocation().getX() : st.px;
                y = flying.hasPositionChanged() ? flying.getLocation().getY() : st.py;
                z = flying.hasPositionChanged() ? flying.getLocation().getZ() : st.pz;
                yaw = flying.hasRotationChanged() ? flying.getLocation().getYaw() : st.lastYaw;
                pitch = flying.hasRotationChanged() ? flying.getLocation().getPitch() : st.lastPitch;
            }
            int ping = grimPlayer != null ? grimPlayer.getTransactionPing() : 0;
            boolean isTeleport = grimPlayer != null && grimPlayer.packetStateData.lastPacketWasTeleport;

            ml.recordCombatTick(
                    uuid,
                    playerName,
                    grimPlayer,
                    ping,
                    yaw, pitch, x, y, z,
                    flying.isOnGround(),
                    isTeleport
            );
            aura.onFlyingTick(
                    uuid,
                    playerName,
                    yaw, pitch, x, y, z,
                    isTeleport,
                    ml.getCloudClient()
            );
        }
    }
}
