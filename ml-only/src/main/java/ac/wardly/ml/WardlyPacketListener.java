package ac.wardly.ml;

import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketReceiveEvent;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientInteractEntity;
import com.github.retrooper.packetevents.wrapper.play.client.WrapperPlayClientPlayerFlying;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMove;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityRelativeMoveAndRotation;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.UUID;

public final class WardlyPacketListener extends PacketListenerAbstract {

    private final WardlyCombatTracker tracker;

    public WardlyPacketListener(WardlyCombatTracker tracker) {
        super(PacketListenerPriority.LOW);
        this.tracker = tracker;
    }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        var type = event.getPacketType();
        if (type == PacketType.Play.Server.RESPAWN || type == PacketType.Play.Server.JOIN_GAME) {
            if (event.getUser() != null && event.getUser().getUUID() != null) {
                tracker.handleRespawnOrWorldChange(event.getUser().getUUID());
            }
            return;
        }
        if (type == PacketType.Play.Server.SPAWN_ENTITY) {
            var pkt = new WrapperPlayServerSpawnEntity(event);
            var pos = pkt.getPosition();
            tracker.updateEntityPosition(pkt.getEntityId(), pos.getX(), pos.getY(), pos.getZ(), 0.3, 1.8);
        } else if (type == PacketType.Play.Server.ENTITY_TELEPORT) {
            var pkt = new WrapperPlayServerEntityTeleport(event);
            var pos = pkt.getPosition();
            tracker.updateEntityPosition(pkt.getEntityId(), pos.getX(), pos.getY(), pos.getZ(), 0.3, 1.8);
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE) {
            var pkt = new WrapperPlayServerEntityRelativeMove(event);
            tracker.updateEntityRelative(pkt.getEntityId(), pkt.getDeltaX(), pkt.getDeltaY(), pkt.getDeltaZ());
        } else if (type == PacketType.Play.Server.ENTITY_RELATIVE_MOVE_AND_ROTATION) {
            var pkt = new WrapperPlayServerEntityRelativeMoveAndRotation(event);
            tracker.updateEntityRelative(pkt.getEntityId(), pkt.getDeltaX(), pkt.getDeltaY(), pkt.getDeltaZ());
        } else if (type == PacketType.Play.Server.DESTROY_ENTITIES) {
            var pkt = new WrapperPlayServerDestroyEntities(event);
            tracker.removeEntities(pkt.getEntityIds());
        }
    }

    @Override
    public void onPacketReceive(PacketReceiveEvent event) {
        if (event.getUser() == null || event.getUser().getUUID() == null) return;
        UUID uuid = event.getUser().getUUID();
        String playerName = event.getUser().getName() != null ? event.getUser().getName() : uuid.toString();
        WardlyCombatTracker.PlayerState st = tracker.getState(uuid);
        tracker.bindEntityId(event.getUser().getEntityId(), st);

        var pType = event.getPacketType();
        if (pType == PacketType.Play.Client.TELEPORT_CONFIRM) {
            tracker.handleTeleportConfirm(uuid);
            return;
        }
        if (pType == PacketType.Play.Client.ANIMATION) {
            tracker.onSwing(uuid, System.currentTimeMillis());
            return;
        }
        if (pType == PacketType.Play.Client.INTERACT_ENTITY) {
            var interact = new WrapperPlayClientInteractEntity(event);
            if (interact.getAction() == WrapperPlayClientInteractEntity.InteractAction.ATTACK) {
                tracker.onAttack(uuid, playerName, interact.getEntityId(), System.currentTimeMillis(), System.nanoTime());
            }
            return;
        }
        if (WrapperPlayClientPlayerFlying.isFlying(pType)) {
            var flying = new WrapperPlayClientPlayerFlying(event);
            double x, y, z;
            float yaw, pitch;
            synchronized (st) {
                x = flying.hasPositionChanged() ? flying.getLocation().getX() : st.px;
                y = flying.hasPositionChanged() ? flying.getLocation().getY() : st.py;
                z = flying.hasPositionChanged() ? flying.getLocation().getZ() : st.pz;
                yaw = flying.hasRotationChanged() ? flying.getLocation().getYaw() : st.lastYaw;
                pitch = flying.hasRotationChanged() ? flying.getLocation().getPitch() : st.lastPitch;
            }
            Player bukkitPlayer = Bukkit.getPlayer(uuid);
            int ping = bukkitPlayer != null ? bukkitPlayer.getPing() : 0;
            double eyeHeight = bukkitPlayer != null ? bukkitPlayer.getEyeHeight() : 1.62;
            tracker.recordFlyingTick(uuid, playerName, ping, yaw, pitch, x, y, z, eyeHeight, flying.isOnGround());
        }
    }
}
