package com.Acrobot.ChestShop.Listeners;

import com.Acrobot.Breeze.Utils.MaterialUtil;
import com.Acrobot.ChestShop.ChestShop;
import com.Acrobot.ChestShop.Configuration.Messages;
import com.Acrobot.ChestShop.Configuration.Properties;
import com.Acrobot.ChestShop.Economy.Economy;
import com.Acrobot.ChestShop.Plugins.IslandWorldHook;
import com.Acrobot.ChestShop.Utils.SpawnerOwnerStorage;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.CreatureSpawner;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.SpawnerSpawnEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.logging.Level;

/**
 * Cancels iron golems from mob spawners and either sells their vanilla drops
 * or puts those drops in a hopper directly underneath the spawner.
 * Auto-sell runs only after that player owns more than {@link #AUTO_SELL_MINIMUM} spawners of that mob type.
 */
public class IronGolemSpawnerListener implements Listener {
    private static final String PAYOUT_FILE = "spawner-payouts.yml";
    private static final int AUTO_SELL_MINIMUM = 100;
    private static final Random RANDOM = new Random();

    private static final Map<String, PendingPayout> pending = new LinkedHashMap<String, PendingPayout>();
    private static File payoutFile;
    private static int taskId = -1;
    private static boolean saveScheduled = false;
    private static boolean closed = false;
    private static boolean loggedIslandLookupFailure = false;

    /**
     * Load payouts saved on the last shutdown. They are paid once the economy plugin is running.
     */
    public static void loadPayments() {
        closed = false;
        payoutFile = new File(ChestShop.getFolder(), PAYOUT_FILE);
        pending.clear();

        if (!payoutFile.exists()) {
            return;
        }

        FileConfiguration config = YamlConfiguration.loadConfiguration(payoutFile);
        for (Map<?, ?> entry : config.getMapList("payouts")) {
            Object ownerValue = entry.get("owner");
            Object worldValue = entry.get("world");
            if (!(ownerValue instanceof String) || !(worldValue instanceof String)) {
                continue;
            }
            String owner = ((String) ownerValue).trim();
            String world = (String) worldValue;
            if (owner.isEmpty() || world.isEmpty()) {
                continue;
            }

            double amount = asDouble(entry.get("amount"));
            PendingPayout payout = new PendingPayout(payoutKey(world, owner), owner, world);
            payout.amount = amount;

            Object items = entry.get("items");
            if (items instanceof Map) {
                for (Map.Entry<?, ?> itemEntry : ((Map<?, ?>) items).entrySet()) {
                    if (!(itemEntry.getKey() instanceof String)) {
                        continue;
                    }
                    Material material = Material.getMaterial((String) itemEntry.getKey());
                    int count = (int) asDouble(itemEntry.getValue());
                    if (material != null && count > 0) {
                        payout.items.put(material, count);
                    }
                }
            }

            if (payout.amount > 0) {
                pending.put(payout.key, payout);
            }
        }

        if (!pending.isEmpty()) {
            ChestShop.getBukkitLogger().info("Loaded " + pending.size() + " unpaid iron golem spawner payouts");
        }
    }

    public static void startTask() {
        if (taskId != -1) {
            return;
        }

        int minutes = Properties.IRON_GOLEM_SPAWNER_PAYOUT_MINUTES;
        if (minutes < 1) {
            minutes = 1;
            ChestShop.getBukkitLogger().warning("IRON_GOLEM_SPAWNER_PAYOUT_MINUTES was less than 1, using 1 minute");
        }
        long intervalTicks = minutes * 60L * 20L;

        if (!pending.isEmpty()) {
            ChestShop.getBukkitServer().getScheduler().runTaskLater(ChestShop.getPlugin(), new Runnable() {
                @Override
                public void run() {
                    payoutAll();
                }
            }, 100L);
            ChestShop.getBukkitLogger().info("Paying " + pending.size()
                    + " saved mob spawner payouts from the last shutdown");
        }

        taskId = ChestShop.getBukkitServer().getScheduler().scheduleSyncRepeatingTask(
                ChestShop.getPlugin(),
                new Runnable() {
                    @Override
                    public void run() {
                        payoutAll();
                    }
                },
                intervalTicks,
                intervalTicks
        );

        ChestShop.getBukkitLogger().info("Mob spawner sales will pay out every " + minutes + " minutes");
    }

    /**
     * Save queued sales without paying. The economy plugin is often already stopping here,
     * so the deposit and the formatted amount are handled on the next startup instead.
     */
    public static void shutdown() {
        closed = true;
        if (taskId != -1) {
            ChestShop.getBukkitServer().getScheduler().cancelTask(taskId);
            taskId = -1;
        }
        savePayments();
        if (!pending.isEmpty()) {
            ChestShop.getBukkitLogger().info("Saved " + pending.size()
                    + " mob spawner payouts to pay on the next startup");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawnerPlace(BlockPlaceEvent event) {
        Block placed = event.getBlockPlaced();
        if (placed == null || placed.getType() != Material.MOB_SPAWNER) {
            return;
        }
        if (event.getPlayer() == null) {
            return;
        }

        String playerName = event.getPlayer().getName();
        EntityType type = readSpawnedType(placed);
        SpawnerOwnerStorage.setOwner(placed.getLocation(), playerName, type);
        logOwnership("Spawner owner set to " + playerName + " at " + formatBlock(placed), playerName, type);

        final Location location = placed.getLocation().clone();
        final String ownerName = playerName;
        ChestShop.getBukkitServer().getScheduler().runTask(ChestShop.getPlugin(), new Runnable() {
            @Override
            public void run() {
                Block block = location.getBlock();
                if (block.getType() != Material.MOB_SPAWNER) {
                    return;
                }
                if (!ownerName.equals(SpawnerOwnerStorage.getOwner(location))) {
                    return;
                }
                EntityType actual = readSpawnedType(block);
                if (actual != null && SpawnerOwnerStorage.updateType(location, actual)) {
                    logOwnership("Updated placed spawner type at " + formatBlock(block), ownerName, actual);
                }
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawnerBreak(BlockBreakEvent event) {
        removeOwnerIfSpawner(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSpawnerExplode(EntityExplodeEvent event) {
        for (Block block : event.blockList()) {
            removeOwnerIfSpawner(block);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onSpawnerSpawn(SpawnerSpawnEvent event) {
        EntityType eventType = event.getEntityType();
        if (eventType != EntityType.IRON_GOLEM && eventType != EntityType.PIG_ZOMBIE) {
            return;
        }

        CreatureSpawner spawner = event.getSpawner();
        if (spawner == null) {
            return;
        }

        Block block = spawner.getBlock();
        if (block == null || block.getType() != Material.MOB_SPAWNER || block.getWorld() == null) {
            return;
        }

        EntityType spawnedType = spawner.getSpawnedType();
        if (spawnedType == null) {
            spawnedType = eventType;
        }

        String owner = SpawnerOwnerStorage.getOwner(block.getLocation());
        if (owner == null) {
            owner = lookupIslandOwner(block.getLocation());
            if (owner == null) {
                return;
            }
            SpawnerOwnerStorage.setOwner(block.getLocation(), owner, spawnedType);
            logOwnership("Auto inserted spawner ownership for " + owner + " at " + formatBlock(block), owner, spawnedType);
        } else if (SpawnerOwnerStorage.updateType(block.getLocation(), spawnedType)) {
            logOwnership("Updated spawner type at " + formatBlock(block), owner, spawnedType);
        }

        if (spawnedType != eventType || !isAutoSellType(spawnedType)
                || SpawnerOwnerStorage.getCount(owner, spawnedType) <= AUTO_SELL_MINIMUM) {
            return;
        }

        List<ItemStack> drops = rollDrops(spawnedType);
        event.setCancelled(true);

        try {
            if (depositInHopperBelow(block, drops)) {
                return;
            }
            queueSellableDrops(owner, block.getWorld(), block.getLocation().add(0.5, 0.5, 0.5), drops);
        } catch (Throwable t) {
            ChestShop.getBukkitLogger().log(Level.WARNING,
                    "Failed to handle " + spawnedType.name() + " spawner drops at " + formatBlock(block), t);
        }
    }

    private static boolean isAutoSellType(EntityType type) {
        return type == EntityType.IRON_GOLEM || type == EntityType.PIG_ZOMBIE;
    }

    private static List<ItemStack> rollDrops(EntityType type) {
        if (type == EntityType.PIG_ZOMBIE) {
            return rollVanillaPigZombieDrops();
        }
        return rollVanillaIronGolemDrops();
    }

    /**
     * Same rolls as this server's EntityIronGolem.dropDeathLoot: 0-2 roses, then 3-5 iron ingots.
     * Looting is not applied.
     */
    private static List<ItemStack> rollVanillaIronGolemDrops() {
        List<ItemStack> drops = new ArrayList<ItemStack>();
        int roses = RANDOM.nextInt(3);
        int ingots = 3 + RANDOM.nextInt(3);
        if (roses > 0) {
            drops.add(new ItemStack(Material.RED_ROSE, roses));
        }
        if (ingots > 0) {
            drops.add(new ItemStack(Material.IRON_INGOT, ingots));
        }
        return drops;
    }

    /**
     * Same item rolls as this server's EntityPigZombie.dropDeathLoot with no looting:
     * 0-1 rotten flesh, 0-1 gold nuggets, and a 5-in-200 gold ingot.
     * The golden sword is equipment, not part of this loot, and is left out.
     */
    private static List<ItemStack> rollVanillaPigZombieDrops() {
        List<ItemStack> drops = new ArrayList<ItemStack>();
        int flesh = RANDOM.nextInt(2);
        int nuggets = RANDOM.nextInt(2);
        if (flesh > 0) {
            drops.add(new ItemStack(Material.ROTTEN_FLESH, flesh));
        }
        if (nuggets > 0) {
            drops.add(new ItemStack(Material.GOLD_NUGGET, nuggets));
        }
        if (RANDOM.nextInt(200) < 5) {
            drops.add(new ItemStack(Material.GOLD_INGOT, 1));
        }
        return drops;
    }

    /**
     * @return true when a hopper was found and the drops were placed into it instead of being sold
     */
    private static boolean depositInHopperBelow(Block spawnerBlock, List<ItemStack> drops) {
        if (spawnerBlock.getY() <= 0) {
            return false;
        }

        Block below = spawnerBlock.getRelative(BlockFace.DOWN);
        if (below.getType() != Material.HOPPER) {
            return false;
        }

        BlockState state = below.getState();
        if (!(state instanceof InventoryHolder)) {
            return false;
        }

        Inventory inventory = ((InventoryHolder) state).getInventory();
        if (inventory == null) {
            return false;
        }

        Location overflowAt = spawnerBlock.getLocation().add(0.5, 0.5, 0.5);
        for (ItemStack drop : drops) {
            if (drop == null || drop.getType() == Material.AIR || drop.getAmount() <= 0) {
                continue;
            }
            HashMap<Integer, ItemStack> leftover = inventory.addItem(drop.clone());
            for (ItemStack left : leftover.values()) {
                if (left != null && left.getType() != Material.AIR && left.getAmount() > 0) {
                    spawnerBlock.getWorld().dropItemNaturally(overflowAt, left);
                }
            }
        }
        return true;
    }

    private static void queueSellableDrops(String owner, World world, Location dropAt, List<ItemStack> drops) {
        double total = 0;
        Map<Material, Integer> sold = new LinkedHashMap<Material, Integer>();

        for (ItemStack drop : drops) {
            if (drop == null || drop.getAmount() <= 0) {
                continue;
            }
            Double price = SellAllManager.getSellPrice(drop.getType());
            if (price == null) {
                world.dropItemNaturally(dropAt, drop.clone());
                continue;
            }
            if (price <= 0) {
                continue;
            }
            total += price * drop.getAmount();
            Integer already = sold.get(drop.getType());
            sold.put(drop.getType(), (already == null ? 0 : already) + drop.getAmount());
        }

        if (total <= 0) {
            return;
        }

        String key = payoutKey(world.getName(), owner);
        PendingPayout payout = pending.get(key);
        if (payout == null) {
            payout = new PendingPayout(key, owner, world.getName());
            pending.put(key, payout);
        }
        payout.amount += total;
        for (Map.Entry<Material, Integer> entry : sold.entrySet()) {
            Integer already = payout.items.get(entry.getKey());
            payout.items.put(entry.getKey(), (already == null ? 0 : already) + entry.getValue());
        }
        schedulePaymentSave();
    }

    private static String lookupIslandOwner(Location location) {
        Plugin islandWorld = Bukkit.getPluginManager().getPlugin("IslandWorld");
        if (islandWorld == null || !islandWorld.isEnabled()) {
            return null;
        }

        try {
            return IslandWorldHook.getIslandOwner(location);
        } catch (Throwable t) {
            if (!loggedIslandLookupFailure) {
                loggedIslandLookupFailure = true;
                ChestShop.getBukkitLogger().log(Level.WARNING, "Could not look up an IslandWorld island owner", t);
            }
            return null;
        }
    }

    private static EntityType readSpawnedType(Block block) {
        BlockState state = block.getState();
        if (state instanceof CreatureSpawner) {
            return ((CreatureSpawner) state).getSpawnedType();
        }
        return null;
    }

    private static void logOwnership(String action, String owner, EntityType type) {
        String typeName = type == null ? "UNKNOWN" : type.name();
        int count = type == null ? 0 : SpawnerOwnerStorage.getCount(owner, type);
        ChestShop.getBukkitLogger().info(action + " (" + typeName + "). " + owner + " now has "
                + count + " " + typeName + " spawners.");
    }

    public static void payoutAll() {
        if (pending.isEmpty()) {
            return;
        }

        List<PendingPayout> due = new ArrayList<PendingPayout>(pending.values());
        for (PendingPayout payout : due) {
            World world = Bukkit.getWorld(payout.worldName);
            if (world == null) {
                ChestShop.getBukkitLogger().warning("Keeping iron golem payout for " + payout.owner
                        + " because world " + payout.worldName + " is not loaded");
                continue;
            }

            Economy.add(payout.owner, world, payout.amount);
            pending.remove(payout.key);
            try {
                notifyOwner(payout);
            } catch (Throwable t) {
                ChestShop.getBukkitLogger().log(Level.WARNING,
                        "Failed to tell " + payout.owner + " about an iron golem spawner payout", t);
            }
            ChestShop.getBukkitLogger().info("SPAWNER SALE: Paid " + payout.owner + " "
                    + payout.amount + " in " + payout.worldName + " for " + describeItems(payout.items));
        }
        savePayments();
    }

    private static void notifyOwner(PendingPayout payout) {
        Player player = Bukkit.getPlayerExact(payout.owner);
        if (player == null || !player.isOnline()) {
            return;
        }

        String formattedPrice = Economy.formatBalance(payout.amount);
        if (formattedPrice == null || formattedPrice.isEmpty()) {
            formattedPrice = Double.toString(payout.amount);
        }
        String message = Messages.prefix(ChatColor.GREEN + "Your mob spawners sold " + ChatColor.YELLOW
                + describeItems(payout.items) + ChatColor.GREEN + " for " + ChatColor.YELLOW
                + formattedPrice + ChatColor.GREEN + "!");
        player.sendMessage(message);
    }

    private static String describeItems(Map<Material, Integer> items) {
        StringBuilder message = new StringBuilder();
        for (Map.Entry<Material, Integer> entry : items.entrySet()) {
            if (message.length() > 0) {
                message.append(", ");
            }
            message.append(entry.getValue()).append(' ')
                    .append(MaterialUtil.getName(new ItemStack(entry.getKey(), entry.getValue())));
        }
        return message.toString();
    }

    private static void schedulePaymentSave() {
        if (closed || saveScheduled || ChestShop.getPlugin() == null) {
            return;
        }
        saveScheduled = true;
        ChestShop.getBukkitServer().getScheduler().runTaskLater(ChestShop.getPlugin(), new Runnable() {
            @Override
            public void run() {
                saveScheduled = false;
                if (!closed) {
                    savePayments();
                }
            }
        }, 20L);
    }

    private static void savePayments() {
        if (payoutFile == null) {
            payoutFile = new File(ChestShop.getFolder(), PAYOUT_FILE);
        }

        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (PendingPayout payout : pending.values()) {
            Map<String, Object> stored = new LinkedHashMap<String, Object>();
            stored.put("owner", payout.owner);
            stored.put("world", payout.worldName);
            stored.put("amount", payout.amount);
            Map<String, Integer> items = new LinkedHashMap<String, Integer>();
            for (Map.Entry<Material, Integer> entry : payout.items.entrySet()) {
                items.put(entry.getKey().name(), entry.getValue());
            }
            stored.put("items", items);
            list.add(stored);
        }

        YamlConfiguration config = new YamlConfiguration();
        config.set("payouts", list);
        try {
            File parent = payoutFile.getParentFile();
            if (parent != null) {
                parent.mkdirs();
            }
            config.save(payoutFile);
        } catch (IOException e) {
            ChestShop.getBukkitLogger().log(Level.SEVERE, "Failed to save iron golem spawner payouts", e);
        }
    }

    private static void removeOwnerIfSpawner(Block block) {
        if (block == null || block.getType() != Material.MOB_SPAWNER) {
            return;
        }
        String owner = SpawnerOwnerStorage.getOwner(block.getLocation());
        String typeName = SpawnerOwnerStorage.getTypeName(block.getLocation());
        if (owner == null) {
            return;
        }
        SpawnerOwnerStorage.removeOwner(block.getLocation());
        EntityType type = entityType(typeName);
        int remaining = type == null ? 0 : SpawnerOwnerStorage.getCount(owner, type);
        ChestShop.getBukkitLogger().info("Spawner owner " + owner + " removed at " + formatBlock(block)
                + " (" + (typeName == null ? "UNKNOWN" : typeName) + "). " + owner + " now has "
                + remaining + " " + (typeName == null ? "UNKNOWN" : typeName) + " spawners.");
    }

    private static EntityType entityType(String typeName) {
        if (typeName == null || typeName.isEmpty() || "UNKNOWN".equals(typeName)) {
            return null;
        }
        try {
            return EntityType.valueOf(typeName);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String formatBlock(Block block) {
        return block.getWorld().getName() + " " + block.getX() + "," + block.getY() + "," + block.getZ();
    }

    private static String payoutKey(String world, String owner) {
        return world + '\u0000' + owner;
    }

    private static double asDouble(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }
        if (value instanceof String) {
            try {
                return Double.parseDouble((String) value);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static final class PendingPayout {
        private final String key;
        private final String owner;
        private final String worldName;
        private double amount;
        private final Map<Material, Integer> items = new LinkedHashMap<Material, Integer>();

        private PendingPayout(String key, String owner, String worldName) {
            this.key = key;
            this.owner = owner;
            this.worldName = worldName;
        }
    }
}
