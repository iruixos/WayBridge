package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.sql.DriverManager;
import java.util.UUID;
import org.bukkit.util.BoundingBox;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class WarpIntegrityTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();
  private final UUID world = UUID.randomUUID(), owner = UUID.randomUUID();
  private final Store.Entry target =
      new Store.Entry("TARGET", "West Gate", owner, world, -17, 63, -1, null);
  private final Store.Entry warp =
      new Store.Entry("WARP", "West Gate", owner, world, 9, 62, 20, owner);

  @Test
  public void migrationBackupTreatsPathAsData() throws Exception {
    var backup = new java.io.File(folder.getRoot(), "server's backup #1.db");
    try (Store store = new Store(folder.getRoot())) {
      store.add(target);
      store.backup(backup);
      assertTrue(backup.isFile());
      try (var connection = DriverManager.getConnection("jdbc:sqlite:" + backup.getAbsolutePath());
          var statement = connection.createStatement();
          var result = statement.executeQuery("PRAGMA integrity_check")) {
        assertTrue(result.next());
        assertEquals("ok", result.getString(1));
      }
    }
  }

  @Test
  public void routeRejectsSourceOrDestinationReplacement() throws Exception {
    try (Store store = new Store(folder.getRoot())) {
      store.add(target);
      store.add(warp);
      Store.Trip first = store.captureTrip(warp, target);
      assertTrue(store.matchesTrip(first));
      store.remove(warp);
      store.add(warp);
      assertFalse(store.matchesTrip(first));
      Store.Trip second = store.captureTrip(warp, target);
      store.remove(target);
      store.add(target);
      assertFalse(store.matchesTrip(second));
      assertNull(store.captureTrip(warp, target));
      assertTrue(store.relink(warp, target));
      assertFalse(store.matchesTrip(second));
      assertTrue(store.matchesTrip(store.captureTrip(warp, target)));
    }
  }

  @Test
  public void committedPositionAndSupportCacheSurviveReopen() throws Exception {
    try (Store store = new Store(folder.getRoot())) {
      store.add(target);
      assertEquals(target, store.cachedAt(world, -17, 63, -1));
      assertFalse(store.maySupportSign(UUID.randomUUID(), -17, 63, -1));
      assertFalse(store.maySupportSign(world, 31, 63, -1));
      assertTrue(store.maySupportSign(world, -20, 60, -4));
      store.add(warp);
      assertThrows(java.sql.SQLException.class, () -> store.add(warp));
      store.remove(warp);
      assertNull(store.cachedAt(world, 9, 62, 20));
      assertFalse(store.maySupportSign(world, 9, 62, 20));
    }
    try (Store reopened = new Store(folder.getRoot())) {
      assertEquals(target, reopened.cachedAt(world, -17, 63, -1));
      assertTrue(reopened.maySupportSign(world, -14, 66, 2));
      reopened.remove(target);
      assertFalse(reopened.maySupportSign(world, -14, 66, 2));
    }
  }

  @Test
  public void areaLookupPreservesStrictBufferedBounds() throws Exception {
    try (Store store = new Store(folder.getRoot())) {
      store.add(target);
      assertTrue(store.overlaps(world, new BoundingBox(-15.01, 64, -1, -14, 65, 0)));
      assertFalse(store.overlaps(world, new BoundingBox(-15, 64, -1, -14, 65, 0)));
      assertFalse(store.overlaps(world, new BoundingBox(-20, 64, -1, -18, 65, 0)));
      assertFalse(store.overlaps(UUID.randomUUID(), new BoundingBox(-18, 62, -2, -15, 65, 1)));
    }
  }

  @Test
  public void linkPagesComeInOrderAndQueryUsesCoveringIndex() throws Exception {
    try (Store store = new Store(folder.getRoot())) {
      store.add(target);
      store.add(warp);
      for (int i = 0; i < 5; i++)
        store.add(new Store.Entry("WARP", target.name(), owner, world, i, 60, 0, owner));
      assertEquals(6, store.linkedCount(target));
      var page = store.linkPage("west gate", owner, 0, 3);
      var rest = store.linkPage("west gate", owner, page.getLast().cursor(), 3);
      assertEquals(3, page.size());
      assertEquals(3, rest.size());
      assertTrue(rest.getFirst().cursor() > page.getLast().cursor());
      try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot() + "/data.db");
          var query = db.createStatement();
          var plan =
              query.executeQuery(
                  "EXPLAIN QUERY PLAN SELECT count(*) FROM signs WHERE kind='WARP' AND target_id='x' AND target_owner='y'")) {
        assertTrue(plan.next());
        assertTrue(plan.getString("detail").contains("warps_by_identity_owner"));
      }
    }
  }

  @Test
  public void multiwordTargetParsingAndCompletion() {
    assertEquals(
        "West Gate",
        InviteArguments.target(new String[] {"invite", "West", "Gate", "Alex"}, false));
    assertEquals(
        "West Gate", InviteArguments.target(new String[] {"invites", "West", "Gate"}, true));
    assertEquals(
        "Gate Station",
        InviteArguments.completion("West Gate Station", new String[] {"invite", "West", "G"}));
    assertEquals(
        "West Gate", InviteArguments.completion("West Gate", new String[] {"invite", "W"}));
  }
}
