package com.iruixos.waybridge;

import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Apply Paper's server-side build limits to edits that do not pass through a player block event. */
final class BuildAccess {
  private BuildAccess() {}

  static boolean allowed(Server server, Player actor, Location at) {
    World world = at.getWorld();
    if (world == null || !world.getWorldBorder().isInside(at)) return false;
    int radius = server.getSpawnRadius();
    if (radius <= 0 || world != server.getRespawnWorld()) return true;
    Location spawn = world.getSpawnLocation();
    if (Math.abs((long) at.getBlockX() - spawn.getBlockX()) > radius
        || Math.abs((long) at.getBlockZ() - spawn.getBlockZ()) > radius) return true;
    // Vanilla enables its square protected spawn only while the operator list is nonempty.
    return (actor != null && actor.isOp()) || server.getOperators().isEmpty();
  }
}
