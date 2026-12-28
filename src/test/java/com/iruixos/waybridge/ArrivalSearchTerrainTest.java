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
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.util.BoundingBox;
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

  // Minimal, fail-fast block grid. Exercise the actual search and revalidation
  // without loading Paper's material registry or running a server in Maven.
  private static final class Terrain {
    record Cell(int x, int y, int z) {}

    final Map<Cell, Material> blocks = new HashMap<>();
    int minHeight = -64, maxHeight = 320;
    double limit = 100;
    boolean eastLoaded = true;
    final World world = stub(World.class, this::worldCall);

    void put(int x, int y, int z, Material type) {
      blocks.put(new Cell(x, y, z), type);
    }

    private Object worldCall(String name, Object[] args) {
      return switch (name) {
        case "getEnvironment" -> World.Environment.NORMAL;
        case "getMinHeight" -> minHeight;
        case "getMaxHeight" -> maxHeight;
        case "isChunkLoaded" -> eastLoaded || (int) args[0] < 1;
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
                case "getBlockData" -> null;
                case "isSolid" -> type(x, y, z) == STONE || type(x, y, z) == MAGMA_BLOCK;
                case "isPassable" -> type(x, y, z) != STONE;
                case "isEmpty" -> type(x, y, z) == AIR;
                case "isLiquid" -> type(x, y, z) == WATER || type(x, y, z) == LAVA;
                case "getCollisionShape" ->
                    stub(
                        VoxelShape.class,
                        (m, ignored) -> {
                          if (!m.equals("getBoundingBoxes")) throw new AssertionError(m);
                          return type(x, y, z) == STONE
                              ? List.of(new BoundingBox(0, 0, 0, 1, 1, 1))
                              : List.of();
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
