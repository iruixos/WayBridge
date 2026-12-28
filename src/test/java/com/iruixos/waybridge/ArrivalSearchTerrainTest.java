package com.iruixos.waybridge;

import static com.iruixos.waybridge.ArrivalSearch.Footprint.PLATFORM;
import static com.iruixos.waybridge.ArrivalSearch.Footprint.SINGLE;
import static org.bukkit.Material.*;
import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.type.Slab;
import org.bukkit.block.data.type.TrapDoor;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;
import org.bukkit.util.VoxelShape;
import org.junit.Test;

public final class ArrivalSearchTerrainTest {
  private final ArrivalSearch search = new ArrivalSearch();
  private final Terrain terrain = new Terrain();

  private ArrivalSearch.Landing find(int radius) {
    return search.find(new Location(terrain.world, 0, 0, 0), radius, 1);
  }

  // Only the centre column is clear. The enclosing walls have no walkable floor beneath them.
  private void pocket(int x) {
    for (int dx = -1; dx <= 1; dx++) {
      for (int dz = -1; dz <= 1; dz++) {
        terrain.put(x + dx, 0, dz, STONE);
        terrain.put(x + dx, 1, dz, STONE);
      }
    }
    open(x, 0, 0);
  }

  private void open(int x, int y, int z) {
    terrain.put(x, 0, z, AIR);
    terrain.put(x, 1, z, AIR);
    terrain.put(x, y - 1, z, STONE);
  }

  private void passage(int x) {
    pocket(x);
    open(x + 1, 0, 0);
    open(x + 2, 0, 0);
  }

  private void floor(int start, int end) {
    for (int x = start; x <= end; x++)
      for (int z = start; z <= end; z++) terrain.put(x, -1, z, STONE);
  }

  @Test
  public void prefersNarrowPassageOverCloserPlatformAndKeepsNearestFallback() {
    floor(0, 1);
    passage(4);
    var single = find(4);
    assertEquals(SINGLE, single.footprint());
    assertEquals(4.5, single.location().getX(), 0);
    assertEquals(.5, single.location().getZ(), 0);
    assertTrue(search.stillSafe(single));
    var platform = find(3);
    assertEquals(PLATFORM, platform.footprint());
    assertEquals(.5, platform.location().getX(), 0);
    assertTrue(search.stillSafe(platform));
    terrain.put(1, -1, 1, AIR);
    assertFalse(search.stillSafe(platform));
    assertNull(find(3));
  }

  @Test
  public void requiresTwoClearBlocksAndTwoDistinctStepsWithoutCornerCutting() {
    pocket(0);
    assertNull(find(1));
    open(1, 0, 1);
    assertNull("diagonal gap", find(1));
    open(1, 0, 0);
    terrain.put(0, 2, 0, STONE);
    var bend = find(1);
    assertEquals(SINGLE, bend.footprint());
    terrain.put(1, 1, 1, STONE);
    assertFalse(search.stillSafe(bend));
    assertNull("one step then back", find(1));
    terrain.put(1, 1, 1, AIR);
    terrain.put(0, 1, 0, STONE);
    assertNull("blocked head", find(1));
    terrain.put(0, 1, 0, OAK_SIGN);
    assertNull("passable sign in the player's head space", find(1));
  }

  @Test
  public void aStepUpOrDownNeedsClearanceAboveTheLowerColumn() {
    for (int dy : new int[] {-1, 1}) {
      terrain.blocks.clear();
      pocket(0);
      open(1, dy, 0);
      open(2, dy, 0);
      assertEquals(SINGLE, find(1).footprint());
      int x = dy < 0 ? 1 : 0;
      int y = Math.min(0, dy) + 2;
      terrain.put(x, y, 0, STONE);
      assertNull("low ceiling on step " + dy, find(1));
      terrain.put(x, y, 0, AIR);
    }
  }

  @Test
  public void aTwoBlockRiseOrFallIsNotAnExit() {
    for (int dy : new int[] {-2, 2}) {
      terrain.blocks.clear();
      passage(0);
      terrain.put(2, -1, 0, AIR);
      open(2, dy, 0);
      assertNull("second step " + dy, find(1));
    }
  }

  @Test
  public void twoAirBlocksAtTheHeightLimitAreEnough() {
    terrain.minHeight = -1;
    terrain.maxHeight = 2;
    passage(0);
    var landing = find(1);
    assertEquals(SINGLE, landing.footprint());
    assertTrue(search.stillSafe(landing));
    terrain.put(2, -1, 0, AIR);
    assertFalse(search.stillSafe(landing));
    assertNull(find(1));
  }

  @Test
  public void aPlatformStillNeedsSafeContactsOnTheSidesOutsideItsFootprint() {
    floor(0, 1);
    var landing = find(1);
    assertEquals(PLATFORM, landing.footprint());
    terrain.put(-1, 1, 0, FIRE);
    assertFalse(search.stillSafe(landing));
  }

  @Test
  public void rejectsContactAndDiagonalHazardsCliffsAndFakeBarriers() {
    passage(0);
    var landing = find(1);
    assertTrue(search.stillSafe(landing));
    for (int z : new int[] {0, 1}) {
      for (int y = -1; y <= 1; y++) {
        for (Material danger : List.of(FIRE, LAVA, WATER, MAGMA_BLOCK, CACTUS, POWDER_SNOW)) {
          terrain.put(-1, y, z, danger);
          assertFalse(danger.name(), search.stillSafe(landing));
          assertNull(danger.name(), find(1));
        }
        terrain.put(-1, y, z, y < 0 ? AIR : STONE);
      }
      terrain.put(-1, 0, z, AIR);
      assertNull("unguarded drop", find(1));
      terrain.put(-1, 0, z, OAK_SIGN);
      assertNull("sign over drop", find(1));
      terrain.put(-1, 0, z, STONE);
    }
    terrain.put(0, 2, 0, LAVA);
    assertNull("overhead lava", find(1));
  }

  @Test
  public void rechecksTheExitAndNeverDowngradesAnInFlightSingleToAPlatform() {
    passage(0);
    var landing = find(1);
    terrain.put(2, -1, 0, MAGMA_BLOCK);
    assertFalse(search.stillSafe(landing));
    assertNull(find(1));
    terrain.blocks.clear();
    floor(-1, 1);
    var selected = find(1);
    assertEquals(SINGLE, selected.footprint());
    terrain.put(-1, -1, -1, AIR);
    assertFalse(search.stillSafe(selected));
    assertEquals(PLATFORM, find(1).footprint());
  }

  @Test
  public void exitMustFitInsideTheBorderAndNeverReadAnUnloadedChunk() {
    passage(14);
    Location sign = new Location(terrain.world, 14, 0, 0);
    var selected = search.find(sign, 1, 1);
    assertEquals(SINGLE, selected.footprint());
    terrain.limit = 16.7;
    assertNull(search.find(sign, 1, 1));
    terrain.limit = 100;
    terrain.eastLoaded = false;
    assertFalse(search.stillSafe(selected));
    assertNull(search.find(sign, 1, 1));
  }

  @Test
  public void prefersTheVisibleFrontOfEachSignAndRechecksItsRotation() {
    floor(-3, 3);
    terrain.put(0, 1, 0, OAK_WALL_SIGN);
    Location sign = new Location(terrain.world, 0, 1, 0);
    ArrivalSearch.Landing previous = null;
    for (BlockFace face :
        List.of(BlockFace.EAST, BlockFace.NORTH, BlockFace.WEST, BlockFace.SOUTH)) {
      terrain.facing = face;
      if (previous != null) assertFalse(search.stillSafe(previous));
      previous = search.find(sign, 3, 2);
      assertEquals(SINGLE, previous.footprint());
      assertEquals(face.getModX(), previous.location().getBlockX());
      assertEquals(face.getModZ(), previous.location().getBlockZ());
      assertTrue(previous.location().getDirection().dot(face.getDirection()) < -.9);
      assertTrue(search.stillSafe(previous));
    }
    terrain.rayHits = List.of(terrain.block(0, 1, 1));
    assertFalse(search.stillSafe(previous));
    assertNull(search.find(sign, 3, 2));
  }

  @Test
  public void theFallbackCannotPutSomeoneThroughAWallOrBehindTheSign() {
    floor(1, 2);
    terrain.put(0, 1, 0, OAK_WALL_SIGN);
    Location sign = new Location(terrain.world, 0, 1, 0);
    var landing = search.find(sign, 3, 2);
    assertEquals(PLATFORM, landing.footprint());
    terrain.rayHits = List.of(terrain.block(1, 1, 0));
    assertFalse(search.stillSafe(landing));
    assertNull(search.find(sign, 3, 2));
    terrain.rayHits = List.of();
    terrain.facing = BlockFace.WEST;
    assertNull(search.find(sign, 3, 2));
  }

  @Test
  public void aCoveredWallSignUsesClearFloorFartherOutAndRechecksTheCover() {
    floor(-3, 3);
    terrain.put(0, 1, 0, OAK_WALL_SIGN);
    terrain.put(1, 1, -1, STONE);
    terrain.put(1, 1, 1, STONE);
    terrain.put(1, 1, 0, SPRUCE_TRAPDOOR);
    terrain.rayHits = List.of(terrain.block(1, 1, 0));
    Location sign = new Location(terrain.world, 0, 1, 0);
    var landing = search.find(sign, 3, 2);
    assertEquals(SINGLE, landing.footprint());
    assertEquals(2.5, landing.location().getX(), 0);
    assertEquals(.5, landing.location().getZ(), 0);
    assertTrue(search.stillSafe(landing));
    terrain.put(1, 1, 0, STONE);
    assertFalse(search.stillSafe(landing));
    assertNull(search.find(sign, 3, 2));
  }

  @Test
  public void onlyTheUprightDryPanelOverTheTextIsExemptFromTheSightCheck() {
    var target = new ArrivalTarget(0, 1, 0, BlockFace.EAST, true);
    var arrival = new Location(terrain.world, 3.5, 0, .5);
    for (Block block :
        List.of(terrain.block(2, 1, 0), terrain.block(1, 0, 0), terrain.block(1, 1, 1))) {
      terrain.put(block.getX(), block.getY(), block.getZ(), SPRUCE_TRAPDOOR);
      terrain.rayHits = List.of(block);
      assertFalse(target.visible(arrival, NexoraGates.NONE));
    }
    terrain.put(1, 1, 0, SPRUCE_TRAPDOOR);
    Block cover = terrain.block(1, 1, 0);
    terrain.rayHits = List.of(cover);
    terrain.hinge = BlockFace.WEST;
    assertTrue(target.visible(arrival, NexoraGates.NONE));
    terrain.hinge = BlockFace.NORTH;
    assertFalse(target.visible(arrival, NexoraGates.NONE));
    terrain.hinge = BlockFace.EAST;
    terrain.upright = false;
    assertFalse(target.visible(arrival, NexoraGates.NONE));
    terrain.upright = true;
    terrain.wet = true;
    assertFalse(target.visible(arrival, NexoraGates.NONE));
    terrain.wet = false;
    terrain.rayHits = List.of(cover, terrain.block(0, 1, 1));
    assertFalse("keep tracing after the cover", target.visible(arrival, NexoraGates.NONE));
  }

  @Test
  public void theCoverCannotSupportThePlayerOrCountAsAnExit() {
    passage(0);
    terrain.put(0, -1, 0, SPRUCE_TRAPDOOR);
    assertNull(find(1));
    terrain.put(0, -1, 0, STONE);
    terrain.put(1, 0, 0, SPRUCE_TRAPDOOR);
    assertNull(find(1));
  }

  @Test
  public void visibilityRequiresEveryChunkAtACornerBeforeTracing() {
    var target = new ArrivalTarget(15, 1, 15, BlockFace.SOUTH_EAST, false);
    var arrival = new Location(terrain.world, 16.5, 0, 16.5);
    terrain.missingCorner = true;
    assertFalse(target.visible(arrival, NexoraGates.NONE));
    assertEquals(0, terrain.traces);
    terrain.missingCorner = false;
    assertTrue(target.visible(arrival, NexoraGates.NONE));
    assertEquals(1, terrain.traces);
    assertFalse(target.visible(new Location(terrain.world, 16.5, 0, 14.5), NexoraGates.NONE));
    assertEquals(1, terrain.traces);
  }

  @Test
  public void usesTheDrySupportSurfaceBelowZeroAndRechecksItsHeight() {
    passage(0);
    terrain.put(1, -1, 0, DIRT_PATH);
    terrain.put(2, -1, 0, FARMLAND);
    for (Material material : List.of(OAK_SLAB, STONE_BRICK_SLAB, DEEPSLATE_TILE_SLAB)) {
      terrain.put(0, -1, 0, material);
      for (Slab.Type half : Slab.Type.values()) {
        terrain.slab = half;
        var landing = find(1);
        assertEquals(SINGLE, landing.footprint());
        assertEquals(half == Slab.Type.BOTTOM ? -.5 : 0, landing.location().getY(), 0);
        assertEquals(-1, ArrivalSearch.floorY(landing.location()));
        assertTrue(search.stillSafe(landing));
        terrain.slab = half == Slab.Type.BOTTOM ? Slab.Type.TOP : Slab.Type.BOTTOM;
        assertFalse(search.stillSafe(landing));
        terrain.wet = true;
        assertNull(find(1));
        terrain.wet = false;
      }
    }
    for (Material floor : List.of(DIRT_PATH, FARMLAND)) {
      terrain.put(0, -1, 0, floor);
      var landing = find(1);
      assertEquals(-1.0 / 16, landing.location().getY(), 0);
      assertTrue(search.stillSafe(landing));
      terrain.put(0, -1, 0, STONE);
      assertFalse(search.stillSafe(landing));
    }
  }

  @Test
  public void mixedSurfacesDoNotAllowAOneAndAHalfBlockStepOrUnevenPlatform() {
    passage(0);
    terrain.put(0, -1, 0, DEEPSLATE_TILE_SLAB);
    open(1, 1, 0);
    assertNull(find(1));
    terrain.put(1, 0, 0, OAK_SLAB);
    assertEquals(SINGLE, find(1).footprint());
    terrain.blocks.clear();
    for (int x = 0; x <= 1; x++)
      for (int z = 0; z <= 1; z++) terrain.put(x, -1, z, STONE_BRICK_SLAB);
    var platform = find(1);
    assertEquals(PLATFORM, platform.footprint());
    assertTrue(search.stillSafe(platform));
    terrain.put(1, -1, 1, DIRT_PATH);
    assertFalse(search.stillSafe(platform));
    assertNull(find(1));
  }

  @Test
  public void virtualGateCellsAreNeitherLandingsNorWalkingSteps() {
    passage(0);
    var landing = find(1);
    for (int x : new int[] {0, 1, 2}) {
      for (int height : new int[] {0, 1}) {
        ArrivalSearch withGate =
            new ArrivalSearch(b -> b.getX() == x && b.getY() == height && b.getZ() == 0);
        assertFalse(withGate.stillSafe(landing));
        assertNull(withGate.find(new Location(terrain.world, 0, 0, 0), 1, 1));
      }
    }
  }

  // Minimal, fail-fast block grid. Exercise the actual search and revalidation
  // without loading Paper's material registry or running a server in Maven.
  private static final class Terrain {
    record Cell(int x, int y, int z) {}

    final Map<Cell, Material> blocks = new HashMap<>();
    int minHeight = -64, maxHeight = 320;
    double limit = 100;
    boolean eastLoaded = true;
    BlockFace facing = BlockFace.EAST;
    Slab.Type slab = Slab.Type.BOTTOM;
    boolean missingCorner, wet;
    List<Block> rayHits = List.of();
    BlockFace hinge = BlockFace.EAST;
    boolean upright = true;
    int traces;
    final World world = stub(World.class, this::worldCall);

    void put(int x, int y, int z, Material type) {
      blocks.put(new Cell(x, y, z), type);
    }

    private Object worldCall(String name, Object[] args) {
      return switch (name) {
        case "getEnvironment" -> World.Environment.NORMAL;
        case "getMinHeight" -> minHeight;
        case "getMaxHeight" -> maxHeight;
        case "isChunkLoaded" ->
            (eastLoaded || (int) args[0] < 1)
                && !(missingCorner && (int) args[0] == 1 && (int) args[1] == 0);
        case "rayTraceBlocks" -> {
          traces++;
          @SuppressWarnings("unchecked")
          Predicate<Block> filter = args.length == 6 ? (Predicate<Block>) args[5] : null;
          for (Block hit : rayHits) {
            if (filter == null || filter.test(hit))
              yield new RayTraceResult(
                  new Vector(hit.getX(), hit.getY(), hit.getZ()), hit, BlockFace.WEST);
          }
          yield null;
        }
        case "getWorldBorder" ->
            stub(
                WorldBorder.class,
                (method, ignored) ->
                    switch (method) {
                      case "getCenter" -> new Location(world, 0, 0, 0);
                      case "getSize" -> 2 * limit;
                      case "getMaxCenterCoordinate" -> 1000.0;
                      default -> throw new AssertionError(method);
                    });
        case "getType" -> type((int) args[0], (int) args[1], (int) args[2]);
        case "getBlockAt" ->
            args[0] instanceof Location l
                ? block(l.getBlockX(), l.getBlockY(), l.getBlockZ())
                : block((int) args[0], (int) args[1], (int) args[2]);
        default -> throw new AssertionError(name);
      };
    }

    private Material type(int x, int y, int z) {
      assertTrue(
          "read outside loaded terrain", (eastLoaded || x < 16) && y >= minHeight && y < maxHeight);
      return blocks.getOrDefault(new Cell(x, y, z), AIR);
    }

    private BoundingBox collision(Material type) {
      return switch (type) {
        case STONE, MAGMA_BLOCK -> new BoundingBox(0, 0, 0, 1, 1, 1);
        case SPRUCE_TRAPDOOR -> new BoundingBox(0, 0, 0, 3.0 / 16, 1, 1);
        case DIRT_PATH, FARMLAND -> new BoundingBox(0, 0, 0, 1, 15.0 / 16, 1);
        case OAK_SLAB, STONE_BRICK_SLAB, DEEPSLATE_TILE_SLAB ->
            new BoundingBox(
                0, slab == Slab.Type.TOP ? .5 : 0, 0, 1, slab == Slab.Type.BOTTOM ? .5 : 1, 1);
        default -> null;
      };
    }

    private Block block(int x, int y, int z) {
      return stub(
          Block.class,
          (method, args) ->
              switch (method) {
                case "getWorld" -> world;
                case "getX" -> x;
                case "getY" -> y;
                case "getZ" -> z;
                case "getRelative" -> {
                  BlockFace face = (BlockFace) args[0];
                  int n = args.length == 2 ? (int) args[1] : 1;
                  yield block(
                      x + n * face.getModX(), y + n * face.getModY(), z + n * face.getModZ());
                }
                case "getType" -> type(x, y, z);
                case "getBlockData" ->
                    switch (type(x, y, z)) {
                      case SPRUCE_TRAPDOOR ->
                          stub(
                              TrapDoor.class,
                              (m, a) ->
                                  switch (m) {
                                    case "isOpen" -> upright;
                                    case "getFacing" -> hinge;
                                    case "isWaterlogged" -> wet;
                                    default -> throw new AssertionError(m);
                                  });
                      case OAK_WALL_SIGN ->
                          stub(
                              WallSign.class,
                              (m, a) ->
                                  switch (m) {
                                    case "getFacing" -> facing;
                                    case "isWaterlogged" -> false;
                                    default -> throw new AssertionError(m);
                                  });
                      case OAK_SLAB, STONE_BRICK_SLAB, DEEPSLATE_TILE_SLAB ->
                          stub(
                              Slab.class,
                              (m, a) ->
                                  switch (m) {
                                    case "getType" -> slab;
                                    case "isWaterlogged" -> wet;
                                    default -> throw new AssertionError(m);
                                  });
                      default -> null;
                    };
                case "isSolid" -> collision(type(x, y, z)) != null;
                case "isPassable" -> collision(type(x, y, z)) == null;
                case "isEmpty" -> type(x, y, z) == AIR;
                case "isLiquid" -> type(x, y, z) == WATER || type(x, y, z) == LAVA;
                case "getCollisionShape" ->
                    stub(
                        VoxelShape.class,
                        (m, ignored) -> {
                          if (!m.equals("getBoundingBoxes")) throw new AssertionError(m);
                          BoundingBox box = collision(type(x, y, z));
                          return box == null ? List.of() : List.of(box);
                        });
                default -> throw new AssertionError(method);
              });
    }

    private static <T> T stub(Class<T> type, BiFunction<String, Object[], Object> response) {
      return type.cast(
          Proxy.newProxyInstance(
              type.getClassLoader(),
              new Class<?>[] {type},
              (self, method, args) -> response.apply(method.getName(), args)));
    }
  }
}
