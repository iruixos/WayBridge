package com.iruixos.waybridge;

import java.io.File;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;

final class Store implements AutoCloseable {
  record Entry(
      String kind, String name, UUID owner, UUID world, int x, int y, int z, UUID targetOwner) {
    String position() {
      return world + ":" + x + ":" + y + ":" + z;
    }

    Location location() {
      World w = Bukkit.getWorld(world);
      return w == null ? null : new Location(w, x, y, z);
    }
  }

  private record Position(UUID world, int x, int y, int z) {}

  private final java.util.Map<Position, Entry> positions = new java.util.HashMap<>();

  private record Section(UUID world, int x, int y, int z) {}

  private final java.util.Map<Section, Integer> supportSections = new java.util.HashMap<>();
  private final SignAreas signAreas = new SignAreas();
  private final Connection db;
  private final NavigableMap<String, Entry> targets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

  boolean hasSigns(UUID world, int cx, int cz) {
    return signAreas.hasSigns(world, cx, cz);
  }

  int signCount() {
    return positions.size();
  }

  java.util.Collection<Entry> targets() {
    return java.util.Collections.unmodifiableCollection(targets.values());
  }

  Entry cachedTarget(String name) {
    return targets.get(name);
  }

  boolean maySupportSign(UUID world, int x, int y, int z) {
    return supportSections.containsKey(new Section(world, x >> 3, y >> 3, z >> 3));
  }

  private void index(Entry entry, boolean add) {
    signAreas.update(entry, add);
    if (entry.kind().equals("TARGET")) {
      if (add) targets.put(entry.name(), entry);
      else targets.remove(entry.name());
    }
    if (add) positions.put(position(entry), entry);
    else positions.remove(position(entry));
    // A sign, its direct support, a connected bed half or that bed's floor
    // cannot be farther than three blocks from the registration.
    for (int x = (entry.x() - 3) >> 3; x <= (entry.x() + 3) >> 3; x++)
      for (int y = (entry.y() - 3) >> 3; y <= (entry.y() + 3) >> 3; y++)
        for (int z = (entry.z() - 3) >> 3; z <= (entry.z() + 3) >> 3; z++) {
          Section section = new Section(entry.world(), x, y, z);
          if (add) supportSections.merge(section, 1, Integer::sum);
          else
            supportSections.computeIfPresent(
                section, (key, count) -> count == 1 ? null : count - 1);
        }
  }

  Entry cachedAt(UUID world, int x, int y, int z) {
    return positions.get(new Position(world, x, y, z));
  }

  private Position position(Entry e) {
    return new Position(e.world(), e.x(), e.y(), e.z());
  }

  boolean overlaps(UUID world, org.bukkit.util.BoundingBox box) {
    return signAreas.overlaps(world, box);
  }

  Store(File folder) throws SQLException {
    if (!folder.isDirectory() && !folder.mkdirs())
      throw new SQLException("Cannot create " + folder);
    db =
        DriverManager.getConnection("jdbc:sqlite:" + new File(folder, "data.db").getAbsolutePath());
    try {
      try (Statement s = db.createStatement()) {
        s.execute("PRAGMA busy_timeout=5000");
        s.execute("PRAGMA journal_mode=WAL");
      }
      db.setAutoCommit(false);
      initializeSchema();
      for (Entry e : all()) index(e, true);
      db.commit();
      db.setAutoCommit(true);
    } catch (SQLException | RuntimeException failure) {
      try {
        db.close();
      } catch (SQLException close) {
        failure.addSuppressed(close);
      }
      throw failure;
    }
  }

  private void initializeSchema() throws SQLException {
    try (Statement s = db.createStatement()) {
      s.execute(
          "CREATE TABLE IF NOT EXISTS signs (kind TEXT NOT NULL, name TEXT NOT NULL COLLATE NOCASE, owner TEXT NOT NULL, world TEXT NOT NULL, x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL, target_owner TEXT, PRIMARY KEY(world,x,y,z))");
      s.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS unique_targets ON signs(name) WHERE kind='TARGET'");
      s.execute("CREATE INDEX IF NOT EXISTS linked_warps ON signs(name, target_owner)");
      s.execute("CREATE INDEX IF NOT EXISTS signs_by_chunk ON signs(world, x, z)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS target_access (target_id TEXT PRIMARY KEY, name TEXT NOT NULL COLLATE NOCASE, owner TEXT NOT NULL, private INTEGER NOT NULL DEFAULT 0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS target_invites (target_id TEXT NOT NULL, player TEXT NOT NULL, PRIMARY KEY(target_id,player))");
      // Add stable identities without destroying existing sign registrations.
      boolean hasId = false;
      try (ResultSet cols = s.executeQuery("PRAGMA table_info(signs)")) {
        while (cols.next()) if ("target_id".equalsIgnoreCase(cols.getString("name"))) hasId = true;
      }
      if (!hasId) s.execute("ALTER TABLE signs ADD COLUMN target_id TEXT");
      boolean hasRegistrationId = false;
      try (ResultSet cols = s.executeQuery("PRAGMA table_info(signs)")) {
        while (cols.next())
          if ("registration_id".equalsIgnoreCase(cols.getString("name"))) hasRegistrationId = true;
      }
      if (!hasRegistrationId) s.execute("ALTER TABLE signs ADD COLUMN registration_id TEXT");
      s.execute(
          "UPDATE signs SET registration_id=lower(hex(randomblob(16))) WHERE registration_id IS NULL");
      s.execute("CREATE UNIQUE INDEX IF NOT EXISTS sign_identities ON signs(registration_id)");
      s.execute(
          "CREATE INDEX IF NOT EXISTS warps_by_identity_owner ON signs(target_id,target_owner) WHERE kind='WARP'");
      s.execute(
          "CREATE UNIQUE INDEX IF NOT EXISTS target_identities ON signs(target_id) WHERE kind='TARGET'");
      // Only the original, pre-identity schema is allowed to infer a link by name.
      // A null link in a newer database is an orphan, including after a restart.
      if (!hasId) {
        try (var rows = s.executeQuery("SELECT rowid FROM signs WHERE kind='TARGET'");
            var update = db.prepareStatement("UPDATE signs SET target_id=? WHERE rowid=?")) {
          while (rows.next()) {
            update.setString(1, UUID.randomUUID().toString());
            update.setLong(2, rows.getLong(1));
            update.executeUpdate();
          }
        }
        s.execute(
            """
            INSERT INTO target_access(target_id,name,owner,private)
              SELECT target_id,name,owner,0 FROM signs WHERE kind='TARGET'
            """);
        s.execute(
            """
            UPDATE signs SET target_id=(SELECT t.target_id FROM signs t
              WHERE t.kind='TARGET' AND t.name=signs.name AND t.owner=signs.target_owner)
            WHERE kind='WARP'
            """);
      }
      // A missing access row must never silently turn a private destination public.
      try (var bad =
          s.executeQuery(
              """
          SELECT t.name FROM signs t LEFT JOIN target_access a ON a.target_id=t.target_id
          WHERE t.kind='TARGET' AND (a.target_id IS NULL OR a.name<>t.name OR a.owner<>t.owner
            OR a.private NOT IN (0,1) OR length(t.target_id)=0) LIMIT 1
          """)) {
        if (bad.next())
          throw new SQLException(
              "Missing or inconsistent access record for "
                  + bad.getString(1)
                  + ". Preserve data.db and restore a verified backup before enabling WayBridge.");
      }
      s.execute(
          "CREATE TABLE IF NOT EXISTS claims (name TEXT PRIMARY KEY COLLATE NOCASE, owner TEXT NOT NULL)");
      s.execute(
          "INSERT OR IGNORE INTO claims(name,owner) SELECT name, owner FROM signs WHERE kind='TARGET'");
    }
  }

  String cleanupIdentity(Entry e) throws SQLException {
    return identityAt(
        e,
        "SELECT registration_id || ':' || coalesce(target_id,'') FROM signs WHERE world=? AND x=? AND y=? AND z=?");
  }

  String registrationId(Entry e) throws SQLException {
    return identityAt(e, "SELECT registration_id FROM signs WHERE world=? AND x=? AND y=? AND z=?");
  }

  String targetId(Entry e) throws SQLException {
    return identityAt(e, "SELECT target_id FROM signs WHERE world=? AND x=? AND y=? AND z=?");
  }

  private String identityAt(Entry e, String sql) throws SQLException {
    try (PreparedStatement p = db.prepareStatement(sql)) {
      p.setString(1, e.world().toString());
      p.setInt(2, e.x());
      p.setInt(3, e.y());
      p.setInt(4, e.z());
      try (ResultSet r = p.executeQuery()) {
        return r.next() ? r.getString(1) : null;
      }
    }
  }

  record Trip(Entry source, Entry target, String sourceId, String targetId, String destinationId) {}

  // One indexed query checks both ends. The target registration can change independently
  // of its network identity when recovering an interrupted migration.
  Trip captureTrip(Entry source, Entry target) throws SQLException {
    if (source == null
        || target == null
        || !"WARP".equals(source.kind())
        || !"TARGET".equals(target.kind())
        || !target.owner().equals(source.targetOwner())
        || !source.name().equalsIgnoreCase(target.name())
        || !source.equals(cachedAt(source.world(), source.x(), source.y(), source.z()))
        || !target.equals(cachedTarget(target.name()))) return null;
    try (var p =
        db.prepareStatement(
            """
        SELECT w.registration_id,t.target_id,t.registration_id FROM signs w
        JOIN signs t ON t.kind='TARGET' AND t.target_id=w.target_id AND t.name=w.name AND t.owner=w.target_owner
        JOIN target_access a ON a.target_id=t.target_id AND a.owner=t.owner AND a.name=t.name
        WHERE w.kind='WARP' AND w.world=? AND w.x=? AND w.y=? AND w.z=? AND w.owner=?
          AND t.world=? AND t.x=? AND t.y=? AND t.z=? AND t.name=? AND t.owner=?
        """)) {
      bindPosition(p, 1, source);
      p.setString(5, source.owner().toString());
      bindPosition(p, 6, target);
      p.setString(10, target.name());
      p.setString(11, target.owner().toString());
      try (var result = p.executeQuery()) {
        if (!result.next() || result.getString(1) == null || result.getString(3) == null)
          return null;
        return new Trip(
            source, target, result.getString(1), result.getString(2), result.getString(3));
      }
    }
  }

  private static void bindPosition(PreparedStatement p, int start, Entry sign) throws SQLException {
    p.setString(start, sign.world().toString());
    p.setInt(start + 1, sign.x());
    p.setInt(start + 2, sign.y());
    p.setInt(start + 3, sign.z());
  }

  boolean matchesTrip(Trip trip) throws SQLException {
    return trip.equals(captureTrip(trip.source(), trip.target()));
  }

  int linkedCount(Entry target) throws SQLException {
    String id = targetId(target);
    if (id == null) return 0;
    try (PreparedStatement p =
        db.prepareStatement(
            "SELECT COUNT(*) FROM signs WHERE kind='WARP' AND target_id=? AND target_owner=?")) {
      p.setString(1, id);
      p.setString(2, target.owner().toString());
      try (ResultSet r = p.executeQuery()) {
        return r.next() ? r.getInt(1) : 0;
      }
    }
  }

  // A relink is an explicit identity change, never an automatic name match.
  boolean relink(Entry warp, Entry target) throws SQLException {
    if (!"WARP".equals(warp.kind())
        || !"TARGET".equals(target.kind())
        || !warp.name().equalsIgnoreCase(target.name())
        || !target.owner().equals(warp.targetOwner())) return false;
    if (!warp.equals(cachedAt(warp.world(), warp.x(), warp.y(), warp.z()))) return false;
    String id = accessId(target);
    try (PreparedStatement p =
        db.prepareStatement(
            "UPDATE signs SET target_id=? WHERE kind='WARP' AND world=? AND x=? AND y=? AND z=? AND name=? AND target_owner=? AND (target_id IS NULL OR target_id<>?)")) {
      p.setString(1, id);
      p.setString(2, warp.world().toString());
      p.setInt(3, warp.x());
      p.setInt(4, warp.y());
      p.setInt(5, warp.z());
      p.setString(6, warp.name());
      p.setString(7, warp.targetOwner().toString());
      p.setString(8, id);
      return p.executeUpdate() == 1;
    }
  }

  boolean validLink(Entry warp, Entry target) throws SQLException {
    return captureTrip(warp, target) != null;
  }

  private static final String ACCESS =
      """
      FROM signs t JOIN target_access a ON a.target_id=t.target_id AND a.owner=t.owner AND a.name=t.name
      WHERE t.kind='TARGET' AND t.world=? AND t.x=? AND t.y=? AND t.z=? AND t.name=? AND t.owner=?
      """;

  private String accessId(Entry target) throws SQLException {
    try (var p = db.prepareStatement("SELECT a.target_id " + ACCESS)) {
      bindTarget(p, 1, target);
      try (var r = p.executeQuery()) {
        if (!r.next())
          throw new SQLException("Target identity or privacy record missing for " + target.name());
        return r.getString(1);
      }
    }
  }

  private static void bindTarget(PreparedStatement p, int start, Entry target) throws SQLException {
    bindPosition(p, start, target);
    p.setString(start + 4, target.name());
    p.setString(start + 5, target.owner().toString());
  }

  boolean isPrivate(Entry target) throws SQLException {
    try (var p = db.prepareStatement("SELECT a.private " + ACCESS)) {
      bindTarget(p, 1, target);
      try (var r = p.executeQuery()) {
        if (!r.next())
          throw new SQLException("Target identity or privacy record missing for " + target.name());
        return r.getInt(1) != 0;
      }
    }
  }

  void setPrivate(Entry target, boolean value) throws SQLException {
    try (var p = db.prepareStatement("UPDATE target_access SET private=? WHERE target_id=?")) {
      p.setInt(1, value ? 1 : 0);
      p.setString(2, accessId(target));
      if (p.executeUpdate() != 1) throw new SQLException("Target identity missing");
    }
  }

  boolean allowed(Entry target, UUID player) throws SQLException {
    try (var p =
        db.prepareStatement(
            """
        SELECT a.private=0 OR a.owner=? OR EXISTS(
          SELECT 1 FROM target_invites i WHERE i.target_id=t.target_id AND i.player=?)
        """
                + ACCESS)) {
      p.setString(1, player.toString());
      p.setString(2, player.toString());
      bindTarget(p, 3, target);
      try (var r = p.executeQuery()) {
        if (!r.next())
          throw new SQLException("Target identity or privacy record missing for " + target.name());
        return r.getBoolean(1);
      }
    }
  }

  void invite(Entry target, UUID player, boolean add) throws SQLException {
    try (var p =
        db.prepareStatement(
            add
                ? "INSERT OR IGNORE INTO target_invites(target_id,player) VALUES(?,?)"
                : "DELETE FROM target_invites WHERE target_id=? AND player=?")) {
      p.setString(1, accessId(target));
      p.setString(2, player.toString());
      p.executeUpdate();
    }
  }

  List<UUID> invites(Entry target) throws SQLException {
    List<UUID> result = new ArrayList<>();
    try (var p = db.prepareStatement("SELECT player FROM target_invites WHERE target_id=?")) {
      p.setString(1, accessId(target));
      try (var r = p.executeQuery()) {
        while (r.next()) result.add(UUID.fromString(r.getString(1)));
      }
    }
    return result;
  }

  private Entry read(ResultSet r) throws SQLException {
    return new Entry(
        r.getString("kind"),
        r.getString("name"),
        UUID.fromString(r.getString("owner")),
        UUID.fromString(r.getString("world")),
        r.getInt("x"),
        r.getInt("y"),
        r.getInt("z"),
        r.getString("target_owner") == null ? null : UUID.fromString(r.getString("target_owner")));
  }

  private List<Entry> query(String sql, Object... args) throws SQLException {
    try (PreparedStatement p = db.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
      try (ResultSet r = p.executeQuery()) {
        List<Entry> out = new ArrayList<>();
        while (r.next()) out.add(read(r));
        return out;
      }
    }
  }

  record PageRow(long cursor, Entry entry, String targetId) {}

  List<PageRow> chunkPage(UUID world, int cx, int cz, long cursor, int limit) throws SQLException {
    return page(
        "SELECT rowid,* FROM signs WHERE world=? AND x>=? AND x<? AND z>=? AND z<? AND rowid>? ORDER BY rowid LIMIT ?",
        world.toString(),
        cx * 16,
        cx * 16 + 16,
        cz * 16,
        cz * 16 + 16,
        cursor,
        limit);
  }

  List<PageRow> linkPage(String name, UUID owner, long cursor, int limit) throws SQLException {
    return page(
        "SELECT rowid,* FROM signs WHERE kind='WARP' AND name=? AND target_owner=? AND rowid>? ORDER BY rowid LIMIT ?",
        name,
        owner.toString(),
        cursor,
        limit);
  }

  private List<PageRow> page(String sql, Object... args) throws SQLException {
    try (var p = db.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
      List<PageRow> rows = new ArrayList<>();
      try (var result = p.executeQuery()) {
        while (result.next())
          rows.add(new PageRow(result.getLong(1), read(result), result.getString("target_id")));
      }
      return rows;
    }
  }

  Entry at(Location l) throws SQLException {
    return query(
            "SELECT * FROM signs WHERE world=? AND x=? AND y=? AND z=?",
            l.getWorld().getUID().toString(),
            l.getBlockX(),
            l.getBlockY(),
            l.getBlockZ())
        .stream()
        .findFirst()
        .orElse(null);
  }

  Entry target(String name) throws SQLException {
    return query("SELECT * FROM signs WHERE kind='TARGET' AND name=?", name).stream()
        .findFirst()
        .orElse(null);
  }

  List<Entry> all() throws SQLException {
    return query("SELECT * FROM signs");
  }

  List<Entry> links(String name, UUID owner) throws SQLException {
    return query(
        "SELECT * FROM signs WHERE kind='WARP' AND name=? AND target_owner=?",
        name,
        owner.toString());
  }

  UUID claim(String name) throws SQLException {
    try (PreparedStatement p = db.prepareStatement("SELECT owner FROM claims WHERE name=?")) {
      p.setString(1, name);
      try (ResultSet r = p.executeQuery()) {
        return r.next() ? UUID.fromString(r.getString(1)) : null;
      }
    }
  }

  record Reservation(String name, UUID owner, int linkedSigns) {}

  Reservation reservation(String name) throws SQLException {
    try (PreparedStatement p =
        db.prepareStatement(
            "SELECT c.name,c.owner,(SELECT COUNT(*) FROM signs s WHERE s.kind='WARP' AND s.name=c.name AND s.target_owner=c.owner) AS links FROM claims c WHERE c.name=?")) {
      p.setString(1, name);
      try (ResultSet r = p.executeQuery()) {
        return r.next()
            ? new Reservation(
                r.getString("name"), UUID.fromString(r.getString("owner")), r.getInt("links"))
            : null;
      }
    }
  }

  List<String> reservations() throws SQLException {
    List<String> out = new ArrayList<>();
    try (PreparedStatement p =
            db.prepareStatement("SELECT name FROM claims ORDER BY name COLLATE NOCASE");
        ResultSet r = p.executeQuery()) {
      while (r.next()) out.add(r.getString(1));
    }
    return out;
  }

  /** Atomic, conditional delete: never remove an active target's name or a changed claim. */
  boolean clearReservation(String name, UUID expectedOwner, int expectedLinks) throws SQLException {
    boolean auto = db.getAutoCommit();
    db.setAutoCommit(false);
    try {
      int changed;
      try (PreparedStatement p =
          db.prepareStatement(
              "DELETE FROM claims WHERE name=? AND owner=? "
                  + "AND NOT EXISTS (SELECT 1 FROM signs WHERE kind='TARGET' AND name=?) "
                  + "AND (SELECT COUNT(*) FROM signs WHERE kind='WARP' AND name=? AND target_owner=?)=?")) {
        p.setString(1, name);
        p.setString(2, expectedOwner.toString());
        p.setString(3, name);
        p.setString(4, name);
        p.setString(5, expectedOwner.toString());
        p.setInt(6, expectedLinks);
        changed = p.executeUpdate();
      }
      db.commit();
      return changed == 1;
    } catch (SQLException ex) {
      db.rollback();
      throw ex;
    } finally {
      db.setAutoCommit(auto);
    }
  }

  void add(Entry e) throws SQLException {
    add(e, false);
  }

  void add(Entry e, boolean privateTarget) throws SQLException {
    insert(e, privateTarget, UUID.randomUUID().toString(), null);
  }

  void addImported(Entry e, boolean privateTarget, String registrationId, String expectedTargetId)
      throws SQLException {
    if (registrationId == null || expectedTargetId == null)
      throw new SQLException("Missing migration identity");
    insert(e, privateTarget, registrationId, expectedTargetId);
  }

  private void insert(
      Entry e, boolean privateTarget, String registrationId, String expectedTargetId)
      throws SQLException {
    boolean auto = db.getAutoCommit();
    db.setAutoCommit(false);
    try {
      boolean target = "TARGET".equals(e.kind());
      String id;
      if (target) {
        try (var p = db.prepareStatement("INSERT OR IGNORE INTO claims(name,owner) VALUES(?,?)")) {
          p.setString(1, e.name());
          p.setString(2, e.owner().toString());
          p.executeUpdate();
        }
        if (!e.owner().equals(claim(e.name())))
          throw new SQLException("Target name is reserved by another owner");
        id = expectedTargetId == null ? UUID.randomUUID().toString() : expectedTargetId;
      } else {
        Entry destination = target(e.name());
        if (!"WARP".equals(e.kind())
            || destination == null
            || !destination.owner().equals(e.targetOwner()))
          throw new SQLException("Target is no longer available");
        id = accessId(destination);
        if (expectedTargetId != null && !expectedTargetId.equals(id))
          throw new SQLException("Target identity changed");
      }
      try (var p =
          db.prepareStatement(
              """
          INSERT INTO signs(kind,name,owner,world,x,y,z,target_owner,registration_id,target_id)
          VALUES(?,?,?,?,?,?,?,?,?,?)
          """)) {
        p.setString(1, e.kind());
        p.setString(2, e.name());
        p.setString(3, e.owner().toString());
        bindPosition(p, 4, e);
        p.setString(8, e.targetOwner() == null ? null : e.targetOwner().toString());
        p.setString(9, registrationId);
        p.setString(10, id);
        p.executeUpdate();
      }
      if (target)
        try (var p =
            db.prepareStatement(
                "INSERT INTO target_access(target_id,name,owner,private) VALUES(?,?,?,?)")) {
          p.setString(1, id);
          p.setString(2, e.name());
          p.setString(3, e.owner().toString());
          p.setInt(4, privateTarget ? 1 : 0);
          p.executeUpdate();
        }
      db.commit();
      index(e, true);
    } catch (SQLException ex) {
      db.rollback();
      throw ex;
    } finally {
      db.setAutoCommit(auto);
    }
  }

  void backup(File destination) throws SQLException {
    try (Statement statement = db.createStatement()) {
      statement.execute("VACUUM INTO '" + destination.getAbsolutePath().replace("'", "''") + "'");
    }
  }

  void remove(Entry e) throws SQLException {
    if (!e.equals(cachedAt(e.world(), e.x(), e.y(), e.z())))
      throw new SQLException("Stale registration");
    boolean auto = db.getAutoCommit();
    db.setAutoCommit(false);
    try {
      String removedTargetId = e.kind().equals("TARGET") ? targetId(e) : null;
      try (PreparedStatement p =
          db.prepareStatement(
              "DELETE FROM signs WHERE world=? AND x=? AND y=? AND z=? AND kind=? AND name=? AND owner=?")) {
        p.setString(1, e.world().toString());
        p.setInt(2, e.x());
        p.setInt(3, e.y());
        p.setInt(4, e.z());
        p.setString(5, e.kind());
        p.setString(6, e.name());
        p.setString(7, e.owner().toString());
        if (p.executeUpdate() != 1)
          throw new SQLException("Sign registration was not found for deletion");
      }
      if (e.kind().equals("TARGET")) {
        String id = removedTargetId;
        if (id != null) {
          try (PreparedStatement p =
              db.prepareStatement("DELETE FROM target_invites WHERE target_id=?")) {
            p.setString(1, id);
            p.executeUpdate();
          }
          try (PreparedStatement p =
              db.prepareStatement("DELETE FROM target_access WHERE target_id=?")) {
            p.setString(1, id);
            p.executeUpdate();
          }
        }
      }
      // Retain ownership reservations while orphaned Warp signs still refer to
      // this owner. Release the name once no target or linked signs remain.
      try (PreparedStatement p =
          db.prepareStatement(
              "DELETE FROM claims WHERE name=? AND NOT EXISTS (SELECT 1 FROM signs WHERE name=? AND (kind='TARGET' OR target_owner=claims.owner))")) {
        p.setString(1, e.name());
        p.setString(2, e.name());
        p.executeUpdate();
      }
      db.commit();
      index(e, false);
    } catch (SQLException ex) {
      db.rollback();
      throw ex;
    } finally {
      db.setAutoCommit(auto);
    }
  }

  @Override
  public void close() throws SQLException {
    db.close();
  }
}
