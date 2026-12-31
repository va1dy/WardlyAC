package ac.grim.grimac.wardly;

import ac.grim.grimac.GrimAPI;
import ac.grim.grimac.platform.api.player.PlatformPlayer;
import ac.grim.grimac.utils.anticheat.MessageUtil;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.protocol.entity.data.EntityData;
import com.github.retrooper.packetevents.protocol.entity.data.EntityDataTypes;
import com.github.retrooper.packetevents.protocol.entity.type.EntityTypes;
import com.github.retrooper.packetevents.util.Vector3d;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerDestroyEntities;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityMetadata;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerEntityTeleport;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSpawnEntity;
import net.kyori.adventure.text.Component;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Admin-only client-side overhead nametag displaying rolling 1m / 5m / 10m ML cheat probabilities
 * below the player's vanilla name tag via PacketEvents (visible only to toggled admins).
 */
public class OverheadStatsManager {

    public static final OverheadStatsManager INSTANCE = new OverheadStatsManager();

    private static final long WINDOW_1M_MS = 60_000L;
    private static final long WINDOW_5M_MS = 300_000L;
    private static final long WINDOW_10M_MS = 600_000L;
    private static final double MAX_VIEW_DISTANCE_SQ = 48.0 * 48.0;

    private record Sample(long timestampMs, double prob, boolean flagged) {}

    private static final class TagState {
        final int entityId;
        String lastMiniText = "";
        long lastMetaMs = 0L;

        TagState(int entityId) {
            this.entityId = entityId;
        }
    }

    private final AtomicInteger nextEntityId = new AtomicInteger(950_000);
    private final Set<UUID> viewers = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Deque<Sample>> samplesByPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, Map<UUID, TagState>> spawnedByViewer = new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "WardlyAC-OverheadTags");
        t.setDaemon(true);
        return t;
    });

    private OverheadStatsManager() {
        scheduler.scheduleAtFixedRate(this::tick, 50, 50, TimeUnit.MILLISECONDS);
    }

    public boolean toggleViewer(UUID viewerUuid) {
        if (viewers.remove(viewerUuid)) {
            destroyAllForViewer(viewerUuid);
            return false;
        }
        viewers.add(viewerUuid);
        return true;
    }

    public boolean isViewing(UUID viewerUuid) {
        return viewers.contains(viewerUuid);
    }

    public void removePlayer(UUID uuid) {
        if (uuid == null) return;
        samplesByPlayer.remove(uuid);
        if (viewers.remove(uuid)) {
            spawnedByViewer.remove(uuid);
        }
    }

    public void shutdown() {
        for (UUID viewerUuid : new ArrayList<>(viewers)) {
            destroyAllForViewer(viewerUuid);
        }
        viewers.clear();
        spawnedByViewer.clear();
        samplesByPlayer.clear();
        scheduler.shutdownNow();
    }

    public void recordSample(UUID playerUuid, double prob, boolean flagged) {
        if (playerUuid == null) return;
        long now = System.currentTimeMillis();
        Deque<Sample> deque = samplesByPlayer.computeIfAbsent(playerUuid, k -> new ArrayDeque<>());
        synchronized (deque) {
            deque.addLast(new Sample(now, prob, flagged));
            pruneOld(deque, now);
        }
    }

    private void pruneOld(Deque<Sample> deque, long now) {
        long cutoff = now - WINDOW_10M_MS;
        while (!deque.isEmpty() && deque.peekFirst().timestampMs < cutoff) {
            deque.pollFirst();
        }
    }

    private String buildLabel(UUID targetUuid, long now) {
        Deque<Sample> deque = samplesByPlayer.get(targetUuid);
        double avg1 = -1, avg5 = -1, avg10 = -1;
        int flags1 = 0, flags5 = 0, flags10 = 0;

        if (deque != null) {
            synchronized (deque) {
                pruneOld(deque, now);
                double sum1 = 0, sum5 = 0, sum10 = 0;
                int c1 = 0, c5 = 0, c10 = 0;
                for (Sample s : deque) {
                    long age = now - s.timestampMs;
                    if (age <= WINDOW_10M_MS) {
                        sum10 += s.prob;
                        c10++;
                        if (s.flagged) flags10++;
                        if (age <= WINDOW_5M_MS) {
                            sum5 += s.prob;
                            c5++;
                            if (s.flagged) flags5++;
                            if (age <= WINDOW_1M_MS) {
                                sum1 += s.prob;
                                c1++;
                                if (s.flagged) flags1++;
                            }
                        }
                    }
                }
                if (c1 > 0) avg1 = (sum1 / c1) * 100.0;
                if (c5 > 0) avg5 = (sum5 / c5) * 100.0;
                if (c10 > 0) avg10 = (sum10 / c10) * 100.0;
            }
        }

        return formatWindow("1м", avg1, flags1)
                + " <#555555>|</#555555> "
                + formatWindow("5м", avg5, flags5)
                + " <#555555>|</#555555> "
                + formatWindow("10м", avg10, flags10);
    }

    private static String formatWindow(String title, double pct, int flags) {
        if (pct < 0) {
            return "<#777777>" + title + ": —</#777777>";
        }
        String color;
        if (flags > 0 || pct >= 75.0) {
            color = "<#FF5555>";
        } else if (pct >= 45.0) {
            color = "<#FFAA00>";
        } else {
            color = "<#55FF55>";
        }
        String flagPart = flags > 0 ? " <#FF5555>(" + flags + "f)" : "";
        return "<#AAAAAA>" + title + ": " + color + String.format("%.0f%%", pct) + flagPart;
    }

    private void tick() {
        if (viewers.isEmpty()) return;
        try {
            long now = System.currentTimeMillis();
            List<PlatformPlayer> online = new ArrayList<>(GrimAPI.INSTANCE.getPlatformPlayerFactory().getOnlinePlayers());

            for (UUID viewerUuid : new ArrayList<>(viewers)) {
                PlatformPlayer viewer = findPlayer(online, viewerUuid);
                if (viewer == null) {
                    viewers.remove(viewerUuid);
                    destroyAllForViewer(viewerUuid);
                    continue;
                }
                updateViewer(viewer, online, now);
            }
        } catch (Throwable t) {
            System.err.println("[WardlyAC][OverheadTags] tick error: " + t.getMessage());
        }
    }

    private PlatformPlayer findPlayer(List<PlatformPlayer> online, UUID uuid) {
        for (PlatformPlayer p : online) {
            if (p.getUniqueId().equals(uuid)) return p;
        }
        return null;
    }

    private void updateViewer(PlatformPlayer viewer, List<PlatformPlayer> online, long now) {
        UUID viewerUuid = viewer.getUniqueId();
        var viewerGp = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(viewerUuid);
        double vx, vy, vz;
        String vWorld;
        if (viewerGp != null && viewerGp.platformPlayer != null && viewerGp.platformPlayer.getWorld() != null) {
            vx = viewerGp.x;
            vy = viewerGp.y;
            vz = viewerGp.z;
            vWorld = viewerGp.platformPlayer.getWorld().getName();
        } else {
            var vLoc = viewer.getLocation();
            if (vLoc == null || vLoc.getWorld() == null) return;
            vx = vLoc.getX();
            vy = vLoc.getY();
            vz = vLoc.getZ();
            vWorld = vLoc.getWorld().getName();
        }
        Map<UUID, TagState> map = spawnedByViewer.computeIfAbsent(viewerUuid, k -> new ConcurrentHashMap<>());
        Set<UUID> activeTargets = new HashSet<>();

        for (PlatformPlayer target : online) {
            UUID targetUuid = target.getUniqueId();
            if (targetUuid.equals(viewerUuid)) continue;
            var gp = GrimAPI.INSTANCE.getPlayerDataManager().getPlayer(targetUuid);
            double tx, ty, tz;
            String tWorld;
            if (gp != null && gp.platformPlayer != null && gp.platformPlayer.getWorld() != null) {
                tx = gp.x;
                ty = gp.y;
                tz = gp.z;
                tWorld = gp.platformPlayer.getWorld().getName();
            } else {
                var tLoc = target.getLocation();
                if (tLoc == null || tLoc.getWorld() == null) continue;
                tx = tLoc.getX();
                ty = tLoc.getY();
                tz = tLoc.getZ();
                tWorld = tLoc.getWorld().getName();
            }
            if (!vWorld.equals(tWorld)) continue;

            double dx = tx - vx;
            double dy = ty - vy;
            double dz = tz - vz;
            if (dx * dx + dy * dy + dz * dz > MAX_VIEW_DISTANCE_SQ) continue;

            activeTargets.add(targetUuid);
            double tagY = ty + (gp != null && gp.isSneaking ? 1.68 : 1.98);
            TagState state = map.get(targetUuid);

            if (state == null) {
                int entityId = nextEntityId.incrementAndGet();
                state = new TagState(entityId);
                map.put(targetUuid, state);
                sendSpawn(viewer, entityId, tx, tagY, tz);
                String mini = buildLabel(targetUuid, now);
                state.lastMiniText = mini;
                state.lastMetaMs = now;
                sendMetadata(viewer, entityId, mini);
            } else {
                sendTeleport(viewer, state.entityId, tx, tagY, tz);
                if (now - state.lastMetaMs >= 500L) {
                    String mini = buildLabel(targetUuid, now);
                    if (!mini.equals(state.lastMiniText) || now - state.lastMetaMs >= 2000L) {
                        state.lastMiniText = mini;
                        sendMetadata(viewer, state.entityId, mini);
                    }
                    state.lastMetaMs = now;
                }
            }
        }

        // Destroy tags for targets that left view/world/server
        Iterator<Map.Entry<UUID, TagState>> it = map.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<UUID, TagState> entry = it.next();
            if (!activeTargets.contains(entry.getKey())) {
                sendDestroy(viewer, new int[]{entry.getValue().entityId});
                it.remove();
            }
        }
    }

    private void destroyAllForViewer(UUID viewerUuid) {
        Map<UUID, TagState> map = spawnedByViewer.remove(viewerUuid);
        if (map == null || map.isEmpty()) return;
        PlatformPlayer viewer = GrimAPI.INSTANCE.getPlatformPlayerFactory().getFromUUID(viewerUuid);
        if (viewer == null) return;
        int[] ids = map.values().stream().mapToInt(s -> s.entityId).toArray();
        sendDestroy(viewer, ids);
    }

    private void sendSpawn(PlatformPlayer viewer, int entityId, double x, double y, double z) {
        WrapperPlayServerSpawnEntity spawn = new WrapperPlayServerSpawnEntity(
                entityId,
                Optional.of(UUID.randomUUID()),
                EntityTypes.ARMOR_STAND,
                new Vector3d(x, y, z),
                0f, 0f, 0f, 0, Optional.empty()
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer.getNative(), spawn);
    }

    private void sendTeleport(PlatformPlayer viewer, int entityId, double x, double y, double z) {
        WrapperPlayServerEntityTeleport tp = new WrapperPlayServerEntityTeleport(
                entityId,
                new Vector3d(x, y, z),
                0f, 0f, false
        );
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer.getNative(), tp);
    }

    private void sendMetadata(PlatformPlayer viewer, int entityId, String miniText) {
        Component comp = MessageUtil.miniMessage(miniText);
        List<EntityData<?>> data = new ArrayList<>(4);
        data.add(new EntityData<>(0, EntityDataTypes.BYTE, (byte) 0x20)); // Invisible
        data.add(new EntityData<>(2, EntityDataTypes.OPTIONAL_ADV_COMPONENT, Optional.of(comp))); // CustomName
        data.add(new EntityData<>(3, EntityDataTypes.BOOLEAN, true)); // CustomNameVisible
        data.add(new EntityData<>(15, EntityDataTypes.BYTE, (byte) 0x10)); // Marker (no hitbox)
        WrapperPlayServerEntityMetadata meta = new WrapperPlayServerEntityMetadata(entityId, data);
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer.getNative(), meta);
    }

    private void sendDestroy(PlatformPlayer viewer, int[] entityIds) {
        if (entityIds.length == 0) return;
        WrapperPlayServerDestroyEntities destroy = new WrapperPlayServerDestroyEntities(entityIds);
        PacketEvents.getAPI().getPlayerManager().sendPacket(viewer.getNative(), destroy);
    }
}
