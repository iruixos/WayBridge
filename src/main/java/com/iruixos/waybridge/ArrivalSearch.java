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
  // An exit may extend two blocks beyond a candidate on the search boundary.
  static final int EXIT_STEPS = 2;

  private static final BlockFace[] CARDINALS = {
    BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST
  };
  private static final BlockFace[] NEIGHBOURS = {
    BlockFace.NORTH, BlockFace.EAST, BlockFace.SOUTH, BlockFace.WEST,
    BlockFace.NORTH_EAST, BlockFace.SOUTH_EAST, BlockFace.SOUTH_WEST, BlockFace.NORTH_WEST
  };

  enum Footprint {
    SINGLE,
    PLATFORM
  }

  // A later terrain change must not silently relax a single landing to the fallback rules.
  record Landing(Location location, Footprint footprint) {}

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

  Landing find(Location signLoc, int horizontal, int vertical) {
    World world = signLoc.getWorld();
    if (world == null || !signLoc.isChunkLoaded() || netherRoof(world, signLoc.getBlockY()))
      return null;
    horizontal = Math.clamp(horizontal, 1, 8);
    vertical = Math.clamp(vertical, 1, 16);
    Border border = Border.snapshot(world);
    int min = world.getMinHeight() + 1;
    int max = Math.min(world.getMaxHeight() - 2, netherRoof(world, 128) ? 127 : Integer.MAX_VALUE);
    int sx = signLoc.getBlockX(), sy = signLoc.getBlockY(), sz = signLoc.getBlockZ();
    // Offsets are already nearest first. Remember only the first valid platform
    // so a farther protected column wins without scanning the terrain twice.
    Offset fallback = null;
    for (Offset offset : arrivalOffsets(horizontal, vertical)) {
      int x = sx + offset.dx(), y = sy + offset.dy(), z = sz + offset.dz();
      if (y < min || y > max || !border.contains(x, z)) continue;
      if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
      // Most cells in the vertical search are air. Avoid materialising Block
      // objects for them, after verifying the candidate chunk is loaded.
      Material floor = world.getType(x, y - 1, z);
      if (isAir(floor) || floor == Material.WATER || floor == Material.LAVA) continue;
      // Once a platform is saved, only an air column can improve on it.
      if (fallback != null && !isAir(world.getType(x, y, z))) continue;
      Block feet = world.getBlockAt(x, y, z);
      if (!safeColumn(feet)) continue;
      if (safeSingle(feet, border)) return landing(signLoc, offset, Footprint.SINGLE);
      if (fallback == null && stableLandingArea(feet, border)) fallback = offset;
    }
    return fallback == null ? null : landing(signLoc, fallback, Footprint.PLATFORM);
  }

  private Landing landing(Location sign, Offset offset, Footprint footprint) {
    Location arrival =
        new Location(
            sign.getWorld(),
            sign.getBlockX() + offset.dx() + 0.5,
            sign.getBlockY() + offset.dy(),
            sign.getBlockZ() + offset.dz() + 0.5);
    orientTowardSign(arrival, sign);
    return new Landing(arrival, footprint);
  }

  // Only the player's column needs headroom. A solid wall can guard a drop
  // beside a narrow passage. A sign or other thin decoration cannot.
  private boolean safeSingle(Block feet, Border border) {
    Block head = feet.getRelative(BlockFace.UP);
    if (!feet.isEmpty() || !head.isEmpty()) return false;
    if (head.getY() + 1 < feet.getWorld().getMaxHeight()
        && hazardous(head.getRelative(BlockFace.UP))) return false;
    for (BlockFace face : NEIGHBOURS)
      if (!safeNeighbour(feet.getRelative(face), border)) return false;
    return hasExit(feet, border);
  }

  private boolean safeNeighbour(Block side, Border border) {
    if (!inside(side, border) || hazardous(side) || hazardous(side.getRelative(BlockFace.UP)))
      return false;
    Block floor = side.getRelative(BlockFace.DOWN);
    if (hazardous(floor)) return false;
    if (fullBlock(floor) || fullBlock(side)) return true;
    // A one-block step down is safe only with a real, dry floor below it.
    return floor.getY() > floor.getWorld().getMinHeight() && safeColumn(floor);
  }

  // Two face-connected steps can turn a corner, but cannot double back or
  // squeeze through diagonal gaps. There are at most four first and twelve second steps.
  private boolean hasExit(Block feet, Border border) {
    for (BlockFace direction : CARDINALS) {
      Block first = step(feet, direction, border);
      if (first == null) continue;
      for (BlockFace next : CARDINALS) {
        if (next != direction.getOppositeFace() && step(first, next, border) != null) return true;
      }
    }
    return false;
  }

  private Block step(Block from, BlockFace direction, Border border) {
    Block side = from.getRelative(direction);
    if (!inside(side, border)) return null;
    if (safeColumn(side)) return side;
    // Moving between levels also needs clearance above the lower column.
    World world = from.getWorld();
    int y = from.getY();
    if (y + 2 < world.getMaxHeight()
        && !netherRoof(world, y + 1)
        && from.getRelative(BlockFace.UP, 2).isEmpty()) {
      Block up = side.getRelative(BlockFace.UP);
      if (safeColumn(up)) return up;
    }
    if (y > world.getMinHeight() + 1 && side.getRelative(BlockFace.UP).isEmpty()) {
      Block down = side.getRelative(BlockFace.DOWN);
      if (safeColumn(down)) return down;
    }
    return null;
  }

  private static boolean isAir(Material type) {
    return type == Material.AIR || type == Material.CAVE_AIR;
  }

  private boolean hazardous(Block block) {
    Material type = block.getType();
    return !isAir(type)
        && (dangerousArrivalBlock(type) || block.isLiquid() || isWaterlogged(block));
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

  // Preserve the original 2x2 test, including contact hazards on all four sides.
  private boolean stableLandingArea(Block feet, Border border) {
    int safeSides = 0;
    for (int i = 0; i < CARDINALS.length; i++) {
      Block side = feet.getRelative(CARDINALS[i]);
      if (!loaded(side) || hazardous(side) || hazardous(side.getRelative(BlockFace.UP)))
        return false;
      if (border.contains(side.getX(), side.getZ()) && safeColumn(side)) safeSides |= (1 << i);
    }
    // Two adjacent safe neighbors guarantee at least an L-shaped footprint;
    // a narrow one-block-wide ledge cannot qualify. Also require the diagonal
    // corner to complete an actual 2x2 floor, not just two disconnected arms.
    for (int i = 0; i < 4; i++) {
      int next = (i + 1) % 4;
      if ((safeSides & (1 << i)) == 0 || (safeSides & (1 << next)) == 0) continue;
      Block diagonal = feet.getRelative(CARDINALS[i]).getRelative(CARDINALS[next]);
      if (inside(diagonal, border) && safeColumn(diagonal)) return true;
    }
    return false;
  }

  private boolean safeColumn(Block feet) {
    Block ground = feet.getRelative(BlockFace.DOWN);
    return ground.isSolid()
        && clear(feet)
        && clear(feet.getRelative(BlockFace.UP))
        && !hazardous(ground)
        && continuousSupport(ground)
        && !hangingSignBelow(ground);
  }

  private boolean clear(Block block) {
    // Passable decorations can still have a collision shape.
    return isAir(block.getType())
        || (block.isPassable()
            && !hazardous(block)
            && block.getCollisionShape().getBoundingBoxes().isEmpty());
  }

  private boolean fullBlock(Block block) {
    return block.isSolid() && continuousSupport(block);
  }

  private boolean continuousSupport(Block block) {
    // Require a continuous, full-height supporting surface. A collision shape made
    // from multiple partial boxes (stairs etc.) is not reliable standing ground.
    var shapes = block.getCollisionShape().getBoundingBoxes();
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

  boolean stillSafe(Landing landing) {
    if (landing == null) return false;
    Location arrival = landing.location();
    World world = arrival.getWorld();
    int y = arrival.getBlockY();
    if (world == null
        || y <= world.getMinHeight()
        || y >= world.getMaxHeight() - 1
        || netherRoof(world, y)) return false;
    int x = arrival.getBlockX(), z = arrival.getBlockZ();
    Border border = Border.snapshot(world);
    if (!border.contains(x, z) || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
    Block feet = world.getBlockAt(x, y, z);
    if (!safeColumn(feet)) return false;
    return switch (landing.footprint()) {
      case SINGLE -> safeSingle(feet, border);
      case PLATFORM -> stableLandingArea(feet, border);
    };
  }

  private boolean hangingSignBelow(Block ground) {
    if (ground.getY() <= ground.getWorld().getMinHeight()) return false;
    Block below = ground.getRelative(BlockFace.DOWN);
    return below.getBlockData() instanceof org.bukkit.block.data.type.HangingSign;
  }

  private static boolean dangerousArrivalBlock(Material type) {
    return switch (type) {
      case LAVA,
          LAVA_CAULDRON,
          FIRE,
          SOUL_FIRE,
          MAGMA_BLOCK,
          CAMPFIRE,
          SOUL_CAMPFIRE,
          CACTUS,
          POWDER_SNOW,
          SWEET_BERRY_BUSH,
          WITHER_ROSE,
          NETHER_PORTAL,
          END_PORTAL,
          END_GATEWAY,
          POINTED_DRIPSTONE,
          SULFUR_SPIKE,
          COBWEB,
          VOID_AIR,
          BUBBLE_COLUMN,
          WATER ->
          true;
      default -> {
        String name = type.name();
        yield name.endsWith("_FENCE") || name.endsWith("_WALL") || name.endsWith("_FENCE_GATE");
      }
    };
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
