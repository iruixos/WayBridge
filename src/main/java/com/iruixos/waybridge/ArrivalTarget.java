package com.iruixos.waybridge;

import java.util.function.Predicate;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.HangingSign;
import org.bukkit.block.data.type.Sign;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.block.data.type.WallHangingSign;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.util.BlockIterator;
import org.bukkit.util.Vector;

/** The registered text is always on the sign's front. Use the physical sign for each trip. */
record ArrivalTarget(int x, int y, int z, BlockFace facing, boolean wall) {
  static ArrivalTarget at(Block block) {
    var data = block.getBlockData();
    BlockFace face =
        switch (data) {
          case WallSign sign -> sign.getFacing();
          case WallHangingSign sign -> sign.getFacing();
          case Sign sign -> sign.getRotation();
          case HangingSign sign -> sign.getRotation();
          case null, default -> BlockFace.SELF;
        };
    return new ArrivalTarget(
        block.getX(), block.getY(), block.getZ(), face, data instanceof WallSign);
  }

  boolean unchanged(World world) {
    return world.isChunkLoaded(x >> 4, z >> 4) && equals(at(world.getBlockAt(x, y, z)));
  }

  static boolean inFront(BlockFace face, int dx, int dz) {
    return face == BlockFace.SELF || dx * face.getModX() + dz * face.getModZ() > 0;
  }

  // A wall sign sits near the supporting block, on the back edge of its own cell.
  // Look and test visibility toward the same point on the board.
  Vector direction(Location arrival) {
    double inset = wall ? .35 : 0;
    return new Vector(
        x + .5 - facing.getModX() * inset - arrival.getX(),
        y + .5 - (arrival.getY() + 1.62),
        z + .5 - facing.getModZ() * inset - arrival.getZ());
  }

  boolean visible(Location arrival, Predicate<Block> gateInterior) {
    if (facing == BlockFace.SELF) return true;
    int ax = arrival.getBlockX(), az = arrival.getBlockZ();
    if (!inFront(facing, ax - x, az - z)) return false;
    World world = arrival.getWorld();
    // A Paper ray can read every chunk between the player and the sign. Check the
    // entire rectangle first, including the two off-axis chunks at a corner.
    for (int cx = Math.min(ax, x) >> 4; cx <= Math.max(ax, x) >> 4; cx++)
      for (int cz = Math.min(az, z) >> 4; cz <= Math.max(az, z) >> 4; cz++)
        if (!world.isChunkLoaded(cx, cz)) return false;
    Vector ray = direction(arrival);
    Location eyes = arrival.clone().add(0, 1.62, 0);
    // Filter only the sign cover. Paper still traces the whole ray for walls and other blockers.
    var hit =
        world.rayTraceBlocks(
            eyes, ray, ray.length(), FluidCollisionMode.NEVER, true, block -> !isSignCover(block));
    if (hit != null && !isTarget(hit.getHitBlock())) return false;
    // A virtual gate has no collision box. Don't look through it to find a landing on its far side.
    if (gateInterior != NexoraGates.NONE) {
      var cells = new BlockIterator(world, eyes.toVector(), ray, 0, (int) Math.ceil(ray.length()));
      while (cells.hasNext()) {
        Block cell = cells.next();
        if (isTarget(cell)) break;
        if (gateInterior.test(cell)) return false;
      }
    }
    return true;
  }

  private boolean isTarget(Block block) {
    return block != null && block.getX() == x && block.getY() == y && block.getZ() == z;
  }

  // An open trapdoor stands upright. Only a dry panel parallel to the board in the very
  // next cell can cover its text. Landing and walking checks still use its real collision shape.
  private boolean isSignCover(Block block) {
    if (block.getY() != y
        || block.getX() != x + facing.getModX()
        || block.getZ() != z + facing.getModZ()) return false;
    return block.getBlockData() instanceof TrapDoor door
        && door.isOpen()
        && !door.isWaterlogged()
        && (door.getFacing() == facing || door.getFacing() == facing.getOppositeFace());
  }
}
