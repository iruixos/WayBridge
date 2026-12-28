package com.iruixos.waybridge;

import static com.iruixos.waybridge.WayBridge.netherRoof;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Slab;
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
  record Landing(Location location, Footprint footprint, ArrivalTarget target) {}

  // The first clear cell above a bottom slab or path has a higher Y than the player's feet.
  private record Standing(Block space, double y) {}

  private final Predicate<Block> gateInterior;

  ArrivalSearch(Predicate<Block> gateInterior) {
    this.gateInterior = gateInterior;
  }

  ArrivalSearch() {
    this(NexoraGates.NONE);
  }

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
    int distance(BlockFace front) {
      // Prefer the centre line to the sides, especially for diagonal standing signs.
      int lateral = dx * front.getModZ() - dz * front.getModX();
      return 5 * (dx * dx + dz * dz) + dy * dy + 8 * lateral * lateral;
    }
  }

  private int cachedHorizontal = -1, cachedVertical = -1;
  private final EnumMap<BlockFace, List<Offset>> offsets = new EnumMap<>(BlockFace.class);

  private List<Offset> arrivalOffsets(int h, int v, BlockFace front) {
    if (h != cachedHorizontal || v != cachedVertical) {
      offsets.clear();
      cachedHorizontal = h;
      cachedVertical = v;
    }
    var cached = offsets.get(front);
    if (cached != null) return cached;
    List<Offset> values = new ArrayList<>();
    for (int x = -h; x <= h; x++)
      for (int z = -h; z <= h; z++)
        if (x * x + z * z <= h * h && ArrivalTarget.inFront(front, x, z)) {
          for (int y = -v; y <= v; y++) values.add(new Offset(x, y, z));
        }
    values.sort(Comparator.comparingInt(o -> o.distance(front)));
    var result = List.copyOf(values);
    offsets.put(front, result);
    return result;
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
    ArrivalTarget target = ArrivalTarget.at(signLoc.getBlock());
    // Remember the first visible platform while checking the remaining protected columns.
    Landing fallback = null;
    for (Offset offset : arrivalOffsets(horizontal, vertical, target.facing())) {
      int x = target.x() + offset.dx(), y = target.y() + offset.dy(), z = target.z() + offset.dz();
      if (y < min || y > max || !border.contains(x, z)) continue;
      if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
      // Most cells in the vertical search are air. Avoid materialising Block
      // objects for them, after verifying the candidate chunk is loaded.
      Material floor = world.getType(x, y - 1, z);
      if (isAir(floor) || floor == Material.WATER || floor == Material.LAVA) continue;
      // Once a platform is saved, only an air column can improve on it.
      if (fallback != null && !isAir(world.getType(x, y, z))) continue;
      Standing spot = standing(world.getBlockAt(x, y, z));
      if (spot == null) continue;
      Location arrival = new Location(world, x + .5, spot.y(), z + .5);
      if (!target.visible(arrival, gateInterior)) continue;
      if (safeSingle(spot, border)) return landing(arrival, target, Footprint.SINGLE);
      if (fallback == null && stableLandingArea(spot, border))
        fallback = landing(arrival, target, Footprint.PLATFORM);
    }
    return fallback;
  }

  private Landing landing(Location arrival, ArrivalTarget target, Footprint footprint) {
    var direction = target.direction(arrival);
    if (direction.lengthSquared() > 0.0001) arrival.setDirection(direction);
    return new Landing(arrival, footprint, target);
  }

  // Only the player's column needs headroom. A solid wall can guard a drop
  // beside a narrow passage. A sign or other thin decoration cannot.
  private boolean safeSingle(Standing spot, Border border) {
    Block feet = spot.space();
    Block head = feet.getRelative(BlockFace.UP);
    if (!feet.isEmpty() || !head.isEmpty()) return false;
    if (head.getY() + 1 < feet.getWorld().getMaxHeight()
        && hazardous(head.getRelative(BlockFace.UP))) return false;
    for (BlockFace face : NEIGHBOURS)
      if (!safeNeighbour(feet.getRelative(face), spot.y(), border)) return false;
    return hasExit(spot, border);
  }

  private boolean safeNeighbour(Block side, double y, Border border) {
    if (!inside(side, border) || hazardous(side) || hazardous(side.getRelative(BlockFace.UP)))
      return false;
    Block floor = side.getRelative(BlockFace.DOWN);
    if (hazardous(floor)) return false;
    if (supportHeight(floor) > 0 || supportHeight(side) > 0) return true;
    // A one-block step down is safe only with a real, dry floor below it.
    if (floor.getY() <= floor.getWorld().getMinHeight()) return false;
    Standing below = standing(floor);
    return below != null && y - below.y() <= 1;
  }

  // Two face-connected steps can turn a corner, but cannot double back or
  // squeeze through diagonal gaps. There are at most four first and twelve second steps.
  private boolean hasExit(Standing feet, Border border) {
    for (BlockFace direction : CARDINALS) {
      Standing first = step(feet, direction, border);
      if (first == null) continue;
      for (BlockFace next : CARDINALS) {
        if (next != direction.getOppositeFace() && step(first, next, border) != null) return true;
      }
    }
    return false;
  }

  private Standing step(Standing source, BlockFace direction, Border border) {
    Block from = source.space();
    Block side = from.getRelative(direction);
    if (!inside(side, border)) return null;
    Standing level = standing(side);
    if (level != null) return level;
    // Moving between levels also needs clearance above the lower column.
    World world = from.getWorld();
    int y = from.getY();
    if (y + 2 < world.getMaxHeight()
        && !netherRoof(world, y + 1)
        && from.getRelative(BlockFace.UP, 2).isEmpty()) {
      Standing up = standing(side.getRelative(BlockFace.UP));
      if (up != null && up.y() - source.y() <= 1) return up;
    }
    if (y > world.getMinHeight() + 1 && side.getRelative(BlockFace.UP).isEmpty()) {
      Standing down = standing(side.getRelative(BlockFace.DOWN));
      if (down != null && source.y() - down.y() <= 1) return down;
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
  private boolean stableLandingArea(Standing spot, Border border) {
    Block feet = spot.space();
    int safeSides = 0;
    for (int i = 0; i < CARDINALS.length; i++) {
      Block side = feet.getRelative(CARDINALS[i]);
      if (!loaded(side) || hazardous(side) || hazardous(side.getRelative(BlockFace.UP)))
        return false;
      if (border.contains(side.getX(), side.getZ()) && sameLevel(side, spot)) safeSides |= (1 << i);
    }
    // Two adjacent safe neighbors guarantee at least an L-shaped footprint;
    // a narrow one-block-wide ledge cannot qualify. Also require the diagonal
    // corner to complete an actual 2x2 floor, not just two disconnected arms.
    for (int i = 0; i < 4; i++) {
      int next = (i + 1) % 4;
      if ((safeSides & (1 << i)) == 0 || (safeSides & (1 << next)) == 0) continue;
      Block diagonal = feet.getRelative(CARDINALS[i]).getRelative(CARDINALS[next]);
      if (inside(diagonal, border) && sameLevel(diagonal, spot)) return true;
    }
    return false;
  }

  private boolean sameLevel(Block space, Standing centre) {
    Standing other = standing(space);
    return other != null && other.y() == centre.y();
  }

  private Standing standing(Block feet) {
    Block ground = feet.getRelative(BlockFace.DOWN);
    if (!ground.isSolid() || !clear(feet)) return null;
    Block head = feet.getRelative(BlockFace.UP);
    if (!clear(head) || hazardous(ground) || hangingSignBelow(ground)) return null;
    double height = supportHeight(ground);
    if (height == 0 || gateInterior.test(feet) || gateInterior.test(head)) return null;
    return new Standing(feet, ground.getY() + height);
  }

  private boolean clear(Block block) {
    // Passable decorations can still have a collision shape.
    return isAir(block.getType())
        || (block.isPassable()
            && !hazardous(block)
            && block.getCollisionShape().getBoundingBoxes().isEmpty());
  }

  // Only named, flat partial floors may relax the full-height rule. Stairs,
  // trapdoors and other irregular surfaces still cannot support a landing.
  private double supportHeight(Block block) {
    if (!block.isSolid()) return 0;
    var shapes = block.getCollisionShape().getBoundingBoxes();
    if (shapes.size() != 1) return 0;
    BoundingBox bounds = shapes.iterator().next();
    if (fullSupport(bounds)) return 1;
    if (bounds.getMinX() != 0
        || bounds.getMaxX() != 1
        || bounds.getMinZ() != 0
        || bounds.getMaxZ() != 1) return 0;
    if (block.getType() == Material.DIRT_PATH
        || block.getType() == Material.FARMLAND
        || block.getBlockData() instanceof Slab) return bounds.getMaxY();
    return 0;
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

  // Works for integer and fractional surfaces, including below Y zero.
  static int floorY(Location arrival) {
    return (int) Math.ceil(arrival.getY()) - 1;
  }

  boolean stillSafe(Landing landing) {
    if (landing == null) return false;
    Location arrival = landing.location();
    World world = arrival.getWorld();
    // A bottom slab, path or farmland shares its block cell with the player's feet.
    int y = floorY(arrival) + 1;
    if (world == null
        || y <= world.getMinHeight()
        || y >= world.getMaxHeight() - 1
        || netherRoof(world, y)
        || !landing.target().unchanged(world)) return false;
    int x = arrival.getBlockX(), z = arrival.getBlockZ();
    Border border = Border.snapshot(world);
    if (!border.contains(x, z) || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
    Standing spot = standing(world.getBlockAt(x, y, z));
    if (spot == null
        || spot.y() != arrival.getY()
        || !landing.target().visible(arrival, gateInterior)) return false;
    return switch (landing.footprint()) {
      case SINGLE -> safeSingle(spot, border);
      case PLATFORM -> stableLandingArea(spot, border);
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
}
