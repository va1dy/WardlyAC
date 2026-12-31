package ac.grim.grimac.platform.bukkit.wardly;

import ac.grim.grimac.platform.bukkit.GrimACBukkitLoaderPlugin;
import ac.grim.grimac.wardly.WardlyAtlasRecorder;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.zip.DeflaterOutputStream;

/**
 * Captures compact, compressed chunk snapshots around a PvP fight for WardlyAC Atlas.
 * Dispatches Bukkit ChunkSnapshot reads safely to the main server thread while running
 * palette encoding, FNV-1a hashing, and Zlib compression off-thread.
 */
public final class BukkitAtlasChunkProvider implements WardlyAtlasRecorder.ChunkProvider {

    private static final int DEFAULT_RADIUS = 2;
    private static final int HALF_HEIGHT = 24;

    private final Map<UUID, String> lastWorldByPlayer = new ConcurrentHashMap<>();

    private record RawSnapshotBatch(String worldName, int minY, int maxY, List<ChunkSnapshot> snapshots) {}

    @Override
    public WardlyAtlasRecorder.WorldCapture capture(UUID playerUuid, double x, double y, double z, int radius) {
        int r = Math.max(1, Math.min(4, radius > 0 ? radius : DEFAULT_RADIUS));
        RawSnapshotBatch batch = collectSnapshotsSafely(playerUuid, x, y, z, r);
        if (batch == null || batch.snapshots().isEmpty()) {
            return new WardlyAtlasRecorder.WorldCapture(batch != null ? batch.worldName() : "unknown", List.of());
        }

        List<WardlyAtlasRecorder.ChunkPayload> result = new ArrayList<>(batch.snapshots().size());
        for (ChunkSnapshot snap : batch.snapshots()) {
            try {
                byte[] raw = encodeCompactChunk(snap, batch.minY(), batch.maxY());
                String hash = fnv1a64Hex(raw);
                byte[] compressed = deflate(raw);
                result.add(new WardlyAtlasRecorder.ChunkPayload(snap.getX(), snap.getZ(), hash, compressed));
            } catch (Exception ignored) {
                // Skip malformed chunk without aborting clip upload
            }
        }
        return new WardlyAtlasRecorder.WorldCapture(batch.worldName(), result);
    }

    @Override
    public String getServerVersion() {
        try {
            return Bukkit.getMinecraftVersion();
        } catch (Throwable ignored) {
            return "1.21.11";
        }
    }

    @Override
    public WardlyAtlasRecorder.ActorEquipment captureEquipment(UUID playerUuid) {
        if (playerUuid == null) return null;
        if (Bukkit.isPrimaryThread()) {
            return readEquipmentOnMainThread(playerUuid);
        }
        if (GrimACBukkitLoaderPlugin.LOADER == null || !GrimACBukkitLoaderPlugin.LOADER.isEnabled()) {
            return null;
        }
        try {
            return Bukkit.getScheduler()
                    .callSyncMethod(GrimACBukkitLoaderPlugin.LOADER, () -> readEquipmentOnMainThread(playerUuid))
                    .get(500, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
            return null;
        }
    }

    private WardlyAtlasRecorder.ActorEquipment readEquipmentOnMainThread(UUID playerUuid) {
        Player p = Bukkit.getPlayer(playerUuid);
        if (p == null) return null;
        World w = p.getWorld();
        if (w != null) {
            lastWorldByPlayer.put(playerUuid, w.getName());
        }
        PlayerInventory inv = p.getInventory();
        return new WardlyAtlasRecorder.ActorEquipment(
                itemKey(inv.getItemInMainHand()),
                itemKey(inv.getItemInOffHand()),
                itemKey(inv.getBoots()),
                itemKey(inv.getLeggings()),
                itemKey(inv.getChestplate()),
                itemKey(inv.getHelmet())
        );
    }

    private static String itemKey(ItemStack stack) {
        if (stack == null || stack.getType() == Material.AIR || stack.getAmount() <= 0) {
            return null;
        }
        return stack.getType().getKey().getKey();
    }

    private RawSnapshotBatch collectSnapshotsSafely(UUID playerUuid, double x, double y, double z, int r) {
        if (Bukkit.isPrimaryThread()) {
            return collectSnapshotsOnMainThread(playerUuid, x, y, z, r);
        }
        if (GrimACBukkitLoaderPlugin.LOADER == null || !GrimACBukkitLoaderPlugin.LOADER.isEnabled()) {
            return null;
        }
        try {
            return Bukkit.getScheduler()
                    .callSyncMethod(GrimACBukkitLoaderPlugin.LOADER, () -> collectSnapshotsOnMainThread(playerUuid, x, y, z, r))
                    .get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            return null;
        }
    }

    private RawSnapshotBatch collectSnapshotsOnMainThread(UUID playerUuid, double x, double y, double z, int r) {
        World world = null;
        Player player = Bukkit.getPlayer(playerUuid);
        if (player != null) {
            world = player.getWorld();
            if (world != null) {
                lastWorldByPlayer.put(playerUuid, world.getName());
            }
        } else {
            String cachedWorld = lastWorldByPlayer.get(playerUuid);
            if (cachedWorld != null) {
                world = Bukkit.getWorld(cachedWorld);
            }
            if (world == null && !Bukkit.getWorlds().isEmpty()) {
                world = Bukkit.getWorlds().get(0);
            }
        }
        if (world == null) {
            return new RawSnapshotBatch("unknown", 0, 0, List.of());
        }
        String worldName = world.getName();
        int centerCx = ((int) Math.floor(x)) >> 4;
        int centerCz = ((int) Math.floor(z)) >> 4;
        int minY = Math.max(world.getMinHeight(), ((int) Math.floor(y)) - HALF_HEIGHT);
        int maxY = Math.min(world.getMaxHeight() - 1, ((int) Math.floor(y)) + HALF_HEIGHT);

        List<ChunkSnapshot> snapshots = new ArrayList<>((r * 2 + 1) * (r * 2 + 1));
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                int cx = centerCx + dx;
                int cz = centerCz + dz;
                if (!world.isChunkLoaded(cx, cz)) continue;
                Chunk chunk = world.getChunkAt(cx, cz);
                snapshots.add(chunk.getChunkSnapshot(false, false, false));
            }
        }
        // Fallback when chunks just unloaded after ban/disconnect: load radius-1 around fight
        if (snapshots.isEmpty()) {
            int fr = Math.min(r, 1);
            for (int dx = -fr; dx <= fr; dx++) {
                for (int dz = -fr; dz <= fr; dz++) {
                    Chunk chunk = world.getChunkAt(centerCx + dx, centerCz + dz);
                    snapshots.add(chunk.getChunkSnapshot(false, false, false));
                }
            }
        }
        return new RawSnapshotBatch(worldName, minY, maxY, snapshots);
    }

    /**
     * Compact palette-encoded chunk slice:
     *   int minY, int maxY, int paletteSize, utf[paletteSize],
     *   for each non-air block: short packed(x,z,yOff), short paletteIdx.
     */
    private static byte[] encodeCompactChunk(ChunkSnapshot snap, int minY, int maxY) throws Exception {
        Map<String, Integer> palette = new HashMap<>();
        List<String> paletteList = new ArrayList<>();
        ByteArrayOutputStream blockBuf = new ByteArrayOutputStream(4096);
        DataOutputStream blocks = new DataOutputStream(blockBuf);
        int count = 0;

        for (int y = minY; y <= maxY; y++) {
            int yOff = y - minY;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    Material mat = snap.getBlockType(x, y, z);
                    if (mat == Material.AIR || mat == Material.CAVE_AIR || mat == Material.VOID_AIR) {
                        continue;
                    }
                    // Include full blockstate properties (facing, half, shape, axis, etc.) so stairs/roofs/doors orient properly
                    String key = snap.getBlockData(x, y, z).getAsString(false);
                    Integer idx = palette.get(key);
                    if (idx == null) {
                        idx = paletteList.size();
                        palette.put(key, idx);
                        paletteList.add(key);
                    }
                    blocks.writeByte((x << 4) | z);
                    blocks.writeByte(yOff);
                    blocks.writeShort(idx);
                    count++;
                }
            }
        }
        blocks.flush();

        ByteArrayOutputStream out = new ByteArrayOutputStream(blockBuf.size() + 256);
        DataOutputStream dos = new DataOutputStream(out);
        dos.writeByte(1); // format version
        dos.writeShort(minY);
        dos.writeShort(maxY);
        dos.writeShort(paletteList.size());
        for (String p : paletteList) {
            dos.writeUTF(p);
        }
        dos.writeInt(count);
        dos.write(blockBuf.toByteArray());
        dos.flush();
        return out.toByteArray();
    }

    private static byte[] deflate(byte[] raw) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length / 2);
        try (DeflaterOutputStream def = new DeflaterOutputStream(out)) {
            def.write(raw);
        }
        return out.toByteArray();
    }

    private static String fnv1a64Hex(byte[] data) {
        long h = 0xcbf29ce484222325L;
        for (byte b : data) {
            h ^= (b & 0xffL);
            h *= 0x100000001b3L;
        }
        return String.format("%016x", h);
    }
}
