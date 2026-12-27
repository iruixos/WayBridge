package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class RegistrationLifecycleTest {
  @Rule public final TemporaryFolder folder = new TemporaryFolder();
  private final UUID world = UUID.randomUUID(),
      owner = UUID.randomUUID(),
      guest = UUID.randomUUID();
  private final Store.Entry target =
      new Store.Entry("TARGET", "West Gate", owner, world, -17, 63, -1, null);
  private final Store.Entry warp =
      new Store.Entry("WARP", "west gate", guest, world, 9, 62, 20, owner);

  private void sql(String... commands) throws SQLException {
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + folder.getRoot() + "/data.db");
        var s = db.createStatement()) {
      for (String command : commands) s.execute(command);
    }
  }

  @Test
  public void legacyUpgradeLinksOnlyTargetsPresentDuringUpgrade() throws Exception {
    sql(
        "CREATE TABLE signs(kind TEXT, name TEXT COLLATE NOCASE, owner TEXT, world TEXT, x INTEGER, y INTEGER,"
            + " z INTEGER, target_owner TEXT, PRIMARY KEY(world,x,y,z))",
        "INSERT INTO signs VALUES ('WARP','west gate','"
            + guest
            + "','"
            + world
            + "',9,62,20,'"
            + owner
            + "')",
        "INSERT INTO signs VALUES ('TARGET','Keep','" + owner + "','" + world + "',1,70,1,NULL)",
        "INSERT INTO signs VALUES ('WARP','Keep','"
            + guest
            + "','"
            + world
            + "',2,70,2,'"
            + owner
            + "')");
    try (var store = new Store(folder.getRoot())) {
      assertEquals(1, store.linkedCount(store.target("Keep")));
      assertNull(store.targetId(warp));
      store.add(target, true);
      assertFalse(store.validLink(warp, target));
    }
    try (var store = new Store(folder.getRoot())) {
      assertFalse("An orphan must stay orphaned after restart", store.validLink(warp, target));
      assertTrue(store.relink(warp, target));
      assertFalse(store.allowed(target, guest));
    }
  }

  @Test
  public void missingAccessDataCannotPublishAPrivateTarget() throws Exception {
    try (var store = new Store(folder.getRoot())) {
      store.add(target, true);
      sql("DELETE FROM target_access");
      assertThrows(SQLException.class, () -> store.allowed(target, guest));
      assertThrows(SQLException.class, () -> store.isPrivate(target));
    }
    assertThrows(
        SQLException.class,
        () -> {
          try (var ignored = new Store(folder.getRoot())) {
            fail("Missing access row accepted");
          }
        });
  }

  @Test
  public void reusingATargetIdentityDoesNotReviveAPreviousCountdown() throws Exception {
    try (var store = new Store(folder.getRoot())) {
      store.add(target);
      store.add(warp);
      var trip = store.captureTrip(warp, target);
      String targetId = store.targetId(target);
      store.remove(target);
      store.addImported(target, false, UUID.randomUUID().toString(), targetId);
      assertFalse(store.matchesTrip(trip));
    }
  }

  @Test
  public void cannotBypassAnOrphanReservationThroughAnImport() throws Exception {
    try (var store = new Store(folder.getRoot())) {
      store.add(target);
      store.add(warp);
      store.remove(target);
      var replacement = new Store.Entry("TARGET", target.name(), guest, world, 5, 80, 5, null);
      assertThrows(
          SQLException.class,
          () ->
              store.addImported(
                  replacement, false, UUID.randomUUID().toString(), UUID.randomUUID().toString()));
      assertNull(store.cachedAt(world, 5, 80, 5));
      assertFalse(store.clearReservation(target.name(), owner, 0));
      assertTrue(store.clearReservation(target.name(), owner, 1));
      store.add(replacement);
      assertFalse(store.relink(warp, replacement));
      store.remove(replacement);
      assertNull(
          "A previous owner's orphans must not reserve the new owner's name",
          store.claim(target.name()));
    }
  }

  @Test
  public void routeAndInvitationsRespectTheCurrentRegistration() throws Exception {
    try (var store = new Store(folder.getRoot())) {
      store.add(target, true);
      store.invite(target, guest, true);
      assertTrue(store.allowed(target, guest));
      store.add(warp);
      store.invite(target, guest, false);
      assertFalse(store.allowed(target, guest));
      assertTrue(store.allowed(target, owner));
      store.remove(target);
      store.add(target, true);
      assertTrue(store.invites(target).isEmpty());
      assertFalse(store.validLink(warp, target));
      assertNull(store.captureTrip(warp, target));
    }
  }

  @Test
  public void obsoleteEntryCannotRemoveADifferentRegistrationAtTheSamePosition() throws Exception {
    try (var store = new Store(folder.getRoot())) {
      store.add(target);
      store.remove(target);
      var next = new Store.Entry("TARGET", "New", guest, world, -17, 63, -1, null);
      store.add(next);
      assertThrows(SQLException.class, () -> store.remove(target));
      assertEquals(next, store.cachedAt(world, -17, 63, -1));
      assertEquals(next, store.target("new"));
    }
  }
}
