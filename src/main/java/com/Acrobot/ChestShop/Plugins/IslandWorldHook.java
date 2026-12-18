package com.Acrobot.ChestShop.Plugins;

import org.bukkit.Location;
import org.bukkit.World;
import pl.islandworld.IslandWorld;
import pl.islandworld.entity.SimpleIsland;

import java.util.Map;

/**
 * Looks up the owner of the IslandWorld island that contains a block.
 * Loaded only when IslandWorld is installed, so ChestShop still starts without it.
 */
public final class IslandWorldHook {
    private IslandWorldHook() {
    }

    public static String getIslandOwner(Location location) {
        if (location == null || location.getWorld() == null) {
            return null;
        }

        IslandWorld islandWorld = IslandWorld.getInstance();
        if (islandWorld == null || !islandWorld.isLoaded()) {
            return null;
        }

        World skyblockWorld = islandWorld.getIslandWorld();
        if (skyblockWorld == null || !skyblockWorld.equals(location.getWorld())) {
            return null;
        }

        SimpleIsland island = null;
        String hash = islandWorld.hashMeFromLoc(location);
        Map<String, SimpleIsland> coords = islandWorld.getCoordList();
        if (hash != null && coords != null) {
            island = coords.get(hash);
        }
        if (island == null) {
            island = islandWorld.xgetIslandOnLoc(location);
        }
        if (island == null || !islandWorld.isInsideIsland(location, island)) {
            return null;
        }

        String owner = island.getOwner();
        if (owner == null || owner.trim().isEmpty()) {
            return null;
        }
        return owner.trim();
    }
}
