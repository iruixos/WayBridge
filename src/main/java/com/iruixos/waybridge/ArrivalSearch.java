package com.iruixos.waybridge;

import static com.iruixos.waybridge.WayBridge.netherRoof;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.util.BoundingBox;

/** Main-thread arrival search, restricted to the terrain already in memory. */
final class ArrivalSearch {
  private static final BlockFace[] CARDINALS = {
    BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST
  };

  // Paper 26.4.1 floors the coordinates passed to WorldBorder.isInside. Compare
  // the player's four actual edges against one border snapshot per search.
  record Border(double minX, double minZ, double maxX, double maxZ) {
    static Border snapshot(World world) {
      var border = world.getWorldBorder();
      Location center = border.getCenter();
      double half = border.getSize() / 2;
      double limit = border.getMaxCenterCoordinate();
      return new Border(
          Math.max(-limit, center.getX() - half),
          Math.max(-limit, center.getZ() - half),
          Math.min(limit, center.getX() + half),
          Math.min(limit, center.getZ() + half));
    }

    boolean contains(int x, int z) {
      return minX <= x + 0.20 && x + 0.80 <= maxX && minZ <= z + 0.20 && z + 0.80 <= maxZ;
    }
  }

  // Locate the nearest safe standing spot, allowing arrival below elevated/hanging signs.
  // Candidate chunks are loaded asynchronously before this method is called; this method
  // never synchronously loads a chunk while checking blocks or hazards.
  private record Offset(int dx, int dy, int dz) {
    int distance() {
      return 5 * (dx * dx + dz * dz) + dy * dy;
    }
  }

  private int cachedHorizontal = -1, cachedVertical = -1;
  private List<Offset> offsets = List.of();

  private List<Offset> arrivalOffsets(int h, int v) {
    if (h != cachedHorizontal || v != cachedVertical) {
      List<Offset> values = new ArrayList<>();
      for (int x = -h; x <= h; x++)
        for (int z = -h; z <= h; z++)
          if (x * x + z * z <= h * h) {
            for (int y = -v; y <= v; y++) values.add(new Offset(x, y, z));
          }
      values.sort(Comparator.comparingInt(Offset::distance));
      offsets = List.copyOf(values);
      cachedHorizontal = h;
      cachedVertical = v;
    }
    return offsets;
  }

  Location find(Location signLoc, int horizontal, int vertical) {
    World world = signLoc.getWorld();
    if (world == null || !signLoc.isChunkLoaded() || netherRoof(world, signLoc.getBlockY()))
      return null;
    horizontal = Math.clamp(horizontal, 1, 8);
    vertical = Math.clamp(vertical, 1, 16);
    Border border = Border.snapshot(world);
    int min = world.getMinHeight() + 1;
    int max = Math.min(world.getMaxHeight() - 2, netherRoof(world, 128) ? 127 : Integer.MAX_VALUE);
    int sx = signLoc.getBlockX(), sy = signLoc.getBlockY(), sz = signLoc.getBlockZ();
    for (Offset offset : arrivalOffsets(horizontal, vertical)) {
      int x = sx + offset.dx(), y = sy + offset.dy(), z = sz + offset.dz();
      if (y < min || y > max || !border.contains(x, z)) continue;
      if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
      // Most cells in the vertical search are air. Avoid materialising Block
      // objects for them, after verifying the candidate chunk is loaded.
      if (!world.getType(x, y - 1, z).isSolid()) continue;
      Block feet = world.getBlockAt(x, y, z);
      Block ground = feet.getRelative(BlockFace.DOWN);
      Block head = feet.getRelative(BlockFace.UP);
      if (!safeStandingSpot(feet, head, ground)) continue;
      // A ledge or a hanging sign support is not a safe place to arrive.
      if (!stableLandingArea(feet, ground, border)) continue;
      Location arrival = new Location(world, x + 0.5, y, z + 0.5);
      orientTowardSign(arrival, signLoc);
      return arrival;
    }
    return null;
  }

  // Validate the player-sized standing column rather than relying on passability alone.
  // A full collision-free 2-block column and a single full-height support surface are
  // conservative: slabs, stairs, open trapdoors and thin ledges are not considered safe.
  private boolean safeStandingSpot(Block feet, Block head, Block ground) {
    if (!safeBasicStandingSpot(feet, head, ground)) return false;
    // Reject adjacent contact hazards, including waterlogged neighbours.
    for (BlockFace face : CARDINALS) {
      Block neighbor = feet.getRelative(face);
      if (!loaded(neighbor) || hazardous(neighbor) || hazardous(head.getRelative(face)))
        return false;
    }
    return true;
  }

  private boolean hazardous(Block block) {
    return dangerousArrivalBlock(block.getType()) || isWaterlogged(block);
  }

  private static boolean loaded(Block block) {
    return block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4);
  }

  private boolean inside(Block block, Border border) {
    return border.contains(block.getX(), block.getZ()) && loaded(block);
  }

  private boolean isWaterlogged(Block block) {
    return block.getBlockData() instanceof org.bukkit.block.data.Waterlogged waterlogged
        && waterlogged.isWaterlogged();
  }

  // Reject landing on the thin support directly over a hanging sign, and ensure
  // the player has a genuinely usable 2x2 standing footprint rather than a
  // precarious single-block outcrop on a cliff face. The neighboring positions
  // must be in already-loaded chunks; arrival checks never force chunk loads.
  private boolean stableLandingArea(Block feet, Block ground, Border border) {
    if (hangingSignBelow(ground)) return false;
    int safeSides = 0;
    for (int i = 0; i < CARDINALS.length; i++) {
      Block side = feet.getRelative(CARDINALS[i]);
      if (inside(side, border) && usableSide(side)) safeSides |= (1 << i);
    }
    // Two adjacent safe neighbors guarantee at least an L-shaped footprint;
    // a narrow one-block-wide ledge cannot qualify. Also require the diagonal
    // corner to complete an actual 2x2 floor, not just two disconnected arms.
    for (int i = 0; i < 4; i++) {
      int next = (i + 1) % 4;
      if ((safeSides & (1 << i)) == 0 || (safeSides & (1 << next)) == 0) continue;
      Block diagonal = feet.getRelative(CARDINALS[i]).getRelative(CARDINALS[next]);
      if (inside(diagonal, border) && usableSide(diagonal)) return true;
    }
    return false;
  }

  private boolean usableSide(Block feet) {
    Block ground = feet.getRelative(BlockFace.DOWN);
    return safeBasicStandingSpot(feet, feet.getRelative(BlockFace.UP), ground)
        && !hangingSignBelow(ground);
  }

  private boolean safeBasicStandingSpot(Block feet, Block head, Block ground) {
    if (!ground.getType().isSolid() || ground.isLiquid() || isWaterlogged(ground)) return false;
    if (dangerousArrivalBlock(ground.getType())
        || dangerousArrivalBlock(feet.getType())
        || dangerousArrivalBlock(head.getType())) return false;
    if (feet.isLiquid() || head.isLiquid() || isWaterlogged(feet) || isWaterlogged(head))
      return false;
    // Passable doesn't imply an empty collision shape (e.g. decorative/interactive blocks).
    // Reject any shape in the occupied feet or head blocks; this also keeps the
    // destination safe for the full 1.8-block-tall player, not just their feet.
    if (!feet.getCollisionShape().getBoundingBoxes().isEmpty()
        || !head.getCollisionShape().getBoundingBoxes().isEmpty()) return false;
    if (!feet.isPassable() || !head.isPassable()) return false;
    // Require a continuous, full-height supporting surface. A collision shape made
    // from multiple partial boxes (stairs etc.) is not reliable standing ground.
    var shapes = ground.getCollisionShape().getBoundingBoxes();
    return shapes.size() == 1 && fullSupport(shapes.iterator().next());
  }

  // Collision boxes are block-local, including at negative world coordinates.
  static boolean fullSupport(BoundingBox bounds) {
    double epsilon = 1.0e-4;
    return Math.abs(bounds.getMinY()) <= epsilon
        && Math.abs(bounds.getMaxY() - 1.0) <= epsilon
        && bounds.getMinX() <= 0.20 + epsilon
        && bounds.getMaxX() >= 0.80 - epsilon
        && bounds.getMinZ() <= 0.20 + epsilon
        && bounds.getMaxZ() >= 0.80 - epsilon;
  }

  boolean stillSafe(Location arrival) {
    if (arrival == null || arrival.getWorld() == null) return false;
    World world = arrival.getWorld();
    if (netherRoof(world, arrival.getBlockY())) return false;
    int x = arrival.getBlockX(), z = arrival.getBlockZ();
    Border border = Border.snapshot(world);
    if (!border.contains(x, z) || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
    Block feet = world.getBlockAt(x, arrival.getBlockY(), z);
    Block head = feet.getRelative(BlockFace.UP);
    Block ground = feet.getRelative(BlockFace.DOWN);
    return safeStandingSpot(feet, head, ground) && stableLandingArea(feet, ground, border);
  }

  private boolean hangingSignBelow(Block ground) {
    if (ground.getY() <= ground.getWorld().getMinHeight()) return false;
    Block below = ground.getRelative(BlockFace.DOWN);
    return below.getBlockData() instanceof org.bukkit.block.data.type.HangingSign;
  }

  private static boolean dangerousArrivalBlock(Material type) {
    String name = type.name();
    return name.equals("LAVA")
        || name.equals("FIRE")
        || name.equals("SOUL_FIRE")
        || name.equals("MAGMA_BLOCK")
        || name.equals("CACTUS")
        || name.equals("CAMPFIRE")
        || name.equals("SOUL_CAMPFIRE")
        || name.equals("POWDER_SNOW")
        || name.equals("SWEET_BERRY_BUSH")
        || name.equals("WITHER_ROSE")
        || name.equals("NETHER_PORTAL")
        || name.equals("END_PORTAL")
        || name.equals("END_GATEWAY")
        || name.equals("POINTED_DRIPSTONE")
        || name.equals("COBWEB")
        || name.equals("VOID_AIR")
        || name.equals("BUBBLE_COLUMN")
        || name.equals("WATER")
        || name.endsWith("_FENCE")
        || name.endsWith("_WALL")
        || name.endsWith("_FENCE_GATE");
  }

  // Location#setDirection expects a direction from the camera (eyes), not the feet.
  // Aim at the visible face of a wall sign rather than the centre of its supporting block.
  private void orientTowardSign(Location arrival, Location signLocation) {
    org.bukkit.util.Vector focus =
        signLocation.toVector().add(new org.bukkit.util.Vector(0.5, 0.5, 0.5));
    if (signLocation.getBlock().getBlockData() instanceof WallSign wall) {
      BlockFace face = wall.getFacing();
      focus.add(new org.bukkit.util.Vector(face.getModX() * 0.45, 0, face.getModZ() * 0.45));
    }
    org.bukkit.util.Vector eyes = arrival.toVector().add(new org.bukkit.util.Vector(0, 1.62, 0));
    org.bukkit.util.Vector direction = focus.subtract(eyes);
    if (direction.lengthSquared() > 0.0001) arrival.setDirection(direction);
  }
}
