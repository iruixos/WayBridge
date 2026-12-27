package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.io.File;
import java.nio.file.Files;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SignWarpSourceTest {
  @Rule public TemporaryFolder folder = new TemporaryFolder();
  private final UUID owner = UUID.randomUUID();

  private File db(String... commands) throws Exception {
    File source = new File(folder.newFolder("Old world #1"), "warps.db");
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + source);
        var s = db.createStatement()) {
      for (String sql : commands) s.execute(sql);
    }
    return source;
  }

  @Test
  public void ambiguousOwnerNeverInheritsAnotherRowsPrivacy() throws Exception {
    var file =
        db(
            "CREATE TABLE warps(name,world,x,y,z,creator_uid,is_private)",
            "INSERT INTO warps VALUES('West','world',1,70,3,'" + owner + "',1)",
            "INSERT INTO warps VALUES('WEST ','world',2,70,4,'" + UUID.randomUUID() + "',0)",
            "INSERT INTO warps VALUES('west','world',2,70,4,'" + UUID.randomUUID() + "',0)",
            "INSERT INTO warps VALUES('Mine','world',1,70,4,'" + owner + "','true')",
            "INSERT INTO warps VALUES('Market','world',1,70,4,'" + owner + "',0)",
            "INSERT INTO warps VALUES('Lost','world',1,70,4,'" + owner + "',NULL)",
            "INSERT INTO warps VALUES('Bad id','world',1,70,4,'1-2-3-4-5',1)");
    byte[] before = Files.readAllBytes(file.toPath());
    var source = SignWarpSource.read(file, 16);
    assertEquals(4, source.skipped());
    assertEquals(3, source.destinations().size());
    assertNull(source.destinations().get("west"));
    assertTrue(source.destinations().get("mine").restricted());
    assertEquals(owner, source.destinations().get("mine").owner());
    assertTrue(source.destinations().get("lost").restricted());
    assertFalse(source.destinations().get("market").restricted());
    assertArrayEquals(before, Files.readAllBytes(file.toPath()));
  }

  @Test
  public void missingPrivacyIsConservativeAndSnapshotDetectsChanges() throws Exception {
    var file =
        db(
            "CREATE TABLE warps(name,world,x,y,z,creator_uuid)",
            "INSERT INTO warps VALUES ('West','world',-3,42,30,'" + owner + "')");
    var first = SignWarpSource.read(file, 16);
    assertFalse(first.hasPrivacy());
    assertTrue(first.destinations().get("west").restricted());
    assertEquals(first, SignWarpSource.read(file, 16));
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + file);
        var s = db.createStatement()) {
      s.executeUpdate("UPDATE warps SET x=1000");
    }
    assertNotEquals(first, SignWarpSource.read(file, 16));
  }

  @Test
  public void sourceReadCannotCreateAMissingDatabase() {
    var missing = new File(folder.getRoot(), "lost.db");
    assertThrows(SQLException.class, () -> SignWarpSource.read(missing, 16));
    assertFalse(missing.exists());
  }

  @Test
  public void invalidFirstOwnerStillMakesTheNameAmbiguous() throws Exception {
    var file =
        db(
            "CREATE TABLE warps(name,world,x,y,z,creator_uuid,is_private)",
            "INSERT INTO warps VALUES('Market','world',0,63,3,'invalid',1)",
            "INSERT INTO warps VALUES('MARKET','world',0,63,3,'" + owner + "',0)");
    var source = SignWarpSource.read(file, 16);
    assertTrue(source.destinations().isEmpty());
    assertEquals(2, source.skipped());
  }

  @Test
  public void malformedCoordinatesCannotBeCoercedIntoARealBlock() throws Exception {
    var file =
        db(
            "CREATE TABLE warps(name,world,x,y,z)",
            "INSERT INTO warps VALUES('String','world','none',63,3)",
            "INSERT INTO warps VALUES('Overflow','world',0,63,4294967296)",
            "INSERT INTO warps VALUES('Fraction','world',0,63.125,0)",
            "INSERT INTO warps VALUES('Valid','world','-7',63.0,0)");
    var source = SignWarpSource.read(file, 16);
    assertEquals(3, source.skipped());
    assertEquals(-7, source.destinations().get("valid").x());
    assertEquals(63, source.destinations().get("valid").y());
  }
}
