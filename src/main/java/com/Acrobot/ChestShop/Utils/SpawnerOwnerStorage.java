package com.Acrobot.ChestShop.Utils;

import com.Acrobot.ChestShop.ChestShop;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Level;

/**
 * Stores who owns each mob spawner, the spawner's mob type, and a cached count of each type per player.
 */
public class SpawnerOwnerStorage {
    private static final String FILE_NAME = "spawner-owners.yml";
    private static final String UNKNOWN_TYPE = "UNKNOWN";
    private static final int CHECKS_PER_TICK = 3;

    private static final Map<String, SpawnerRecord> spawners = new LinkedHashMap<String, SpawnerRecord>();
    private static final Map<String, Map<String, Integer>> counts = new LinkedHashMap<String, Map<String, Integer>>();
    private static File storageFile;
    private static int verifyTaskId = -1;
    private static boolean verifyAgain = false;
    private static boolean saveScheduled = false;

    private SpawnerOwnerStorage() {
    }

    public static void initialize() {
        storageFile = new File(ChestShop.getFolder(), FILE_NAME);
        if (!storageFile.exists()) {
            try {
                File parent = storageFile.getParentFile();
                if (parent != null) {
                    parent.mkdirs();
                }
                storageFile.createNewFile();
            } catch (IOException e) {
                ChestShop.getBukkitLogger().log(Level.SEVERE, "Failed to create spawner owner file", e);
            }
        }

        spawners.clear();
        counts.clear();
        FileConfiguration config = YamlConfiguration.loadConfiguration(storageFile);
        for (Map<?, ?> entry : config.getMapList("spawners")) {
            Object world = entry.get("world");
            Object owner = entry.get("owner");
            if (!(world instanceof String) || !(owner instanceof String)) {
                continue;
            }
            String ownerName = ((String) owner).trim();
            if (ownerName.isEmpty()) {
                continue;
            }
            Integer x = asInt(entry.get("x"));
            Integer y = asInt(entry.get("y"));
            Integer z = asInt(entry.get("z"));
            if (x == null || y == null || z == null) {
                continue;
            }
            String type = entry.get("type") instanceof String ? ((String) entry.get("type")).trim() : null;
            if (type == null || type.isEmpty()) {
                type = UNKNOWN_TYPE;
            }
            String key = key((String) world, x, y, z);
            spawners.put(key, new SpawnerRecord((String) world, x, y, z, ownerName, type));
        }

        rebuildCounts();
        ChestShop.getBukkitLogger().info("Loaded " + spawners.size() + " mob spawner owners");
        ChestShop.getBukkitLogger().info("Spawner owner check will start in 30 seconds");
        scheduleVerify(30L * 20L, true);
    }

    /**
     * Check saved spawners a few positions per tick so chunk loads do not stall the server.
     * One follow-up pass runs later when some worlds were not loaded yet.
     */
    private static void scheduleVerify(final long delayTicks, final boolean retryIfWorldsMissing) {
        if (ChestShop.getPlugin() == null) {
            return;
        }
        if (verifyTaskId != -1) {
            verifyAgain = true;
            return;
        }
        ChestShop.getBukkitServer().getScheduler().runTaskLater(ChestShop.getPlugin(), new Runnable() {
            @Override
            public void run() {
                startVerify(retryIfWorldsMissing);
            }
        }, delayTicks);
    }

    private static void startVerify(boolean retryIfWorldsMissing) {
        if (verifyTaskId != -1) {
            verifyAgain = true;
            return;
        }
        final List<String> keys = new ArrayList<String>(spawners.keySet());
        ChestShop.getBukkitLogger().info("Checking " + keys.size() + " tracked spawners, "
                + CHECKS_PER_TICK + " positions per tick");
        verifyTaskId = ChestShop.getBukkitServer().getScheduler().scheduleSyncRepeatingTask(
                ChestShop.getPlugin(),
                new VerifyTask(keys, retryIfWorldsMissing),
                1L,
                1L
        );
    }

    private static final class VerifyTask implements Runnable {
        private final List<String> keys;
        private final boolean retryIfWorldsMissing;
        private int index;
        private int removed;
        private int typeUpdates;
        private int skipped;
        private int missing;
        private final Set<String> missingWorlds = new LinkedHashSet<String>();

        private VerifyTask(List<String> keys, boolean retryIfWorldsMissing) {
            this.keys = keys;
            this.retryIfWorldsMissing = retryIfWorldsMissing;
        }

        @Override
        public void run() {
            int budget = CHECKS_PER_TICK;
            while (budget > 0 && index < keys.size()) {
                check(keys.get(index));
                index++;
                budget--;
            }
            if (index < keys.size()) {
                return;
            }

            int taskId = verifyTaskId;
            verifyTaskId = -1;
            if (taskId != -1) {
                ChestShop.getBukkitServer().getScheduler().cancelTask(taskId);
            }

            rebuildCounts();
            save();
            if (!missingWorlds.isEmpty()) {
                ChestShop.getBukkitLogger().warning("Skipped " + missing + " spawners in unloaded worlds: " + missingWorlds);
            }
            ChestShop.getBukkitLogger().info("Checked " + keys.size() + " tracked spawners: removed " + removed
                    + " missing, updated " + typeUpdates + " types, skipped " + (missing + skipped) + ".");
            for (Map.Entry<String, Map<String, Integer>> playerEntry : counts.entrySet()) {
                ChestShop.getBukkitLogger().info("Spawner counts for " + playerEntry.getKey() + ": "
                        + formatCounts(playerEntry.getValue()));
            }

            if (missing > 0 && retryIfWorldsMissing) {
                ChestShop.getBukkitLogger().info("Rechecking spawner owners whose worlds were not loaded in 10 seconds");
                verifyAgain = false;
                scheduleVerify(200L, false);
            } else if (verifyAgain) {
                verifyAgain = false;
                scheduleVerify(1L, retryIfWorldsMissing);
            }
        }

        private void check(String key) {
            SpawnerRecord record = spawners.get(key);
            if (record == null) {
                return;
            }
            World world = Bukkit.getWorld(record.world);
            if (world == null) {
                missing++;
                missingWorlds.add(record.world);
                return;
            }

            int chunkX = record.x >> 4;
            int chunkZ = record.z >> 4;
            boolean wasLoaded = world.isChunkLoaded(chunkX, chunkZ);
            if (!wasLoaded) {
                world.loadChunk(chunkX, chunkZ);
            }
            try {
                Block block = world.getBlockAt(record.x, record.y, record.z);
                if (block.getType() != Material.MOB_SPAWNER) {
                    spawners.remove(key);
                    adjustCount(record.owner, record.type, -1);
                    removed++;
                    ChestShop.getBukkitLogger().info("Removed nonexistent spawner owned by " + record.owner
                            + " at " + format(record));
                    return;
                }
                String actual = readSpawnerType(block);
                if (actual != null && !actual.equals(record.type)) {
                    adjustCount(record.owner, record.type, -1);
                    ChestShop.getBukkitLogger().info("Updated spawner type at " + format(record)
                            + " from " + record.type + " to " + actual + " for " + record.owner);
                    record.type = actual;
                    adjustCount(record.owner, record.type, 1);
                    typeUpdates++;
                }
            } catch (Throwable t) {
                skipped++;
                ChestShop.getBukkitLogger().log(Level.WARNING, "Could not check spawner at " + format(record), t);
            } finally {
                if (!wasLoaded) {
                    world.unloadChunkRequest(chunkX, chunkZ);
                }
            }
        }
    }

    public static void setOwner(Location location, String owner, EntityType type) {
        if (location == null || location.getWorld() == null || owner == null || owner.trim().isEmpty()) {
            return;
        }
        String typeName = type == null ? UNKNOWN_TYPE : type.name();
        String ownerName = owner.trim();
        String key = key(location);
        SpawnerRecord existing = spawners.get(key);
        if (existing != null && ownerName.equals(existing.owner) && typeName.equals(existing.type)) {
            return;
        }
        if (existing != null) {
            adjustCount(existing.owner, existing.type, -1);
        }
        SpawnerRecord record = new SpawnerRecord(location.getWorld().getName(), location.getBlockX(),
                location.getBlockY(), location.getBlockZ(), ownerName, typeName);
        spawners.put(key, record);
        adjustCount(ownerName, typeName, 1);
        scheduleSave();
    }

    /**
     * @return true when the stored mob type changed
     */
    public static boolean updateType(Location location, EntityType type) {
        if (location == null || location.getWorld() == null || type == null) {
            return false;
        }
        SpawnerRecord record = spawners.get(key(location));
        if (record == null || type.name().equals(record.type)) {
            return false;
        }
        adjustCount(record.owner, record.type, -1);
        record.type = type.name();
        adjustCount(record.owner, record.type, 1);
        scheduleSave();
        return true;
    }

    public static void removeOwner(Location location) {
        if (location == null || location.getWorld() == null) {
            return;
        }
        SpawnerRecord removed = spawners.remove(key(location));
        if (removed == null) {
            return;
        }
        adjustCount(removed.owner, removed.type, -1);
        scheduleSave();
    }

    /**
     * Write the owner file once, a second after the latest change, instead of once per placed spawner.
     */
    private static void scheduleSave() {
        if (saveScheduled || ChestShop.getPlugin() == null) {
            return;
        }
        saveScheduled = true;
        ChestShop.getBukkitServer().getScheduler().runTaskLater(ChestShop.getPlugin(), new Runnable() {
            @Override
            public void run() {
                saveScheduled = false;
                save();
            }
        }, 20L);
    }

    /**
     * Write any ownership changes that have not reached disk yet.
     */
    public static void flush() {
        saveScheduled = false;
        save();
    }

    public static String getOwner(Location location) {
        SpawnerRecord record = getRecord(location);
        return record == null ? null : record.owner;
    }

    public static String getTypeName(Location location) {
        SpawnerRecord record = getRecord(location);
        return record == null ? null : record.type;
    }

    public static int getCount(String owner, EntityType type) {
        if (owner == null || type == null) {
            return 0;
        }
        Map<String, Integer> byType = counts.get(owner);
        if (byType == null) {
            return 0;
        }
        Integer count = byType.get(type.name());
        return count == null ? 0 : count;
    }

    private static SpawnerRecord getRecord(Location location) {
        if (location == null || location.getWorld() == null) {
            return null;
        }
        return spawners.get(key(location));
    }

    private static void rebuildCounts() {
        counts.clear();
        for (SpawnerRecord record : spawners.values()) {
            adjustCount(record.owner, record.type, 1);
        }
    }

    private static void adjustCount(String owner, String type, int delta) {
        if (owner == null || owner.isEmpty() || type == null || type.isEmpty() || delta == 0) {
            return;
        }
        Map<String, Integer> byType = counts.get(owner);
        if (byType == null) {
            if (delta < 0) {
                return;
            }
            byType = new LinkedHashMap<String, Integer>();
            counts.put(owner, byType);
        }
        int current = byType.containsKey(type) ? byType.get(type) : 0;
        int next = current + delta;
        if (next <= 0) {
            byType.remove(type);
            if (byType.isEmpty()) {
                counts.remove(owner);
            }
        } else {
            byType.put(type, next);
        }
    }

    private static String readSpawnerType(Block block) {
        try {
            BlockState state = block.getState();
            if (!(state instanceof CreatureSpawner)) {
                return null;
            }
            EntityType type = ((CreatureSpawner) state).getSpawnedType();
            return type == null ? null : type.name();
        } catch (NullPointerException ex) {
            // The chunk can report a spawner block before its tile entity exists.
            return null;
        }
    }

    private static void save() {
        if (storageFile == null) {
            return;
        }

        YamlConfiguration config = new YamlConfiguration();
        config.options().header("Cached spawner counts by player and mob type. Auto-sell reads these numbers instead of scanning every block.");

        ConfigurationSection countSection = config.createSection("counts");
        for (Map.Entry<String, Map<String, Integer>> playerEntry : counts.entrySet()) {
            ConfigurationSection playerSection = countSection.createSection(playerEntry.getKey());
            for (Map.Entry<String, Integer> typeEntry : playerEntry.getValue().entrySet()) {
                playerSection.set(typeEntry.getKey(), typeEntry.getValue());
            }
        }

        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (SpawnerRecord record : spawners.values()) {
            Map<String, Object> stored = new LinkedHashMap<String, Object>();
            stored.put("world", record.world);
            stored.put("x", record.x);
            stored.put("y", record.y);
            stored.put("z", record.z);
            stored.put("owner", record.owner);
            stored.put("type", record.type);
            list.add(stored);
        }
        config.set("spawners", list);

        try {
            config.save(storageFile);
        } catch (Exception e) {
            ChestShop.getBukkitLogger().log(Level.SEVERE, "Failed to save spawner owners", e);
        }
    }

    private static String formatCounts(Map<String, Integer> byType) {
        StringBuilder message = new StringBuilder();
        for (Map.Entry<String, Integer> entry : byType.entrySet()) {
            if (message.length() > 0) {
                message.append(", ");
            }
            message.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return message.toString();
    }

    private static String format(SpawnerRecord record) {
        return record.world + " " + record.x + "," + record.y + "," + record.z;
    }

    private static String key(Location location) {
        return key(location.getWorld().getName(), location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }

    private static String key(String world, int x, int y, int z) {
        return world + '\u0000' + x + '\u0000' + y + '\u0000' + z;
    }

    private static Integer asInt(Object value) {
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt((String) value);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static final class SpawnerRecord {
        private final String world;
        private final int x;
        private final int y;
        private final int z;
        private final String owner;
        private String type;

        private SpawnerRecord(String world, int x, int y, int z, String owner, String type) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.owner = owner;
            this.type = type;
        }
    }
}
