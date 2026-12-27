package com.iruixos.waybridge;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** A read-only snapshot for both discovery and the final migration preflight. */
record SignWarpSource(
    Map<String, Destination> destinations, int skipped, boolean hasOwners, boolean hasPrivacy) {
  record Destination(
      String name, String world, int x, int y, int z, UUID owner, boolean restricted) {}

  SignWarpSource {
    destinations = Map.copyOf(destinations);
  }

  // SQLite's getInt silently converts text, truncates fractions and wraps large values.
  private static Integer coordinate(String raw) {
    if (raw == null) return null;
    try {
      return new BigDecimal(raw.trim()).intValueExact();
    } catch (NumberFormatException | ArithmeticException malformed) {
      return null;
    }
  }

  static SignWarpSource read(File file, int maxNameLength) throws IOException, SQLException {
    String path = file.getCanonicalFile().toURI().toASCIIString();
    var byName = new HashMap<String, Destination>();
    var seen = new HashSet<String>();
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + path + "?mode=ro");
        var stmt = db.createStatement()) {
      var columns = new HashSet<String>();
      try (var info = stmt.executeQuery("PRAGMA table_info(warps)")) {
        while (info.next()) columns.add(info.getString("name").toLowerCase(Locale.ROOT));
      }
      for (String required : List.of("name", "world", "x", "y", "z")) {
        if (!columns.contains(required)) throw new SQLException("Missing warps." + required);
      }
      String ownerColumn =
          columns.contains("creator_uuid")
              ? "creator_uuid"
              : columns.contains("creator_uid") ? "creator_uid" : "NULL";
      boolean hasPrivacy = columns.contains("is_private");
      String query =
          "SELECT name,world,x,y,z,"
              + ownerColumn
              + ","
              + (hasPrivacy ? "is_private" : "NULL")
              + " FROM warps";
      int total = 0;
      try (var rows = stmt.executeQuery(query)) {
        while (rows.next()) {
          total++;
          String name = rows.getString(1), world = rows.getString(2);
          if (name == null || name.isBlank()) continue;
          name = name.trim();
          String key = name.toLowerCase(Locale.ROOT);
          // Neither the first row's owner nor the last row's privacy is authoritative
          // for two legacy names that collide under WayBridge's naming rules.
          // Count even a malformed first row. A valid duplicate cannot override it.
          if (!seen.add(key)) {
            byName.remove(key);
            continue;
          }
          if (!WayBridge.validName(name, maxNameLength) || world == null || world.isBlank())
            continue;
          Integer x = coordinate(rows.getString(3));
          Integer y = coordinate(rows.getString(4));
          Integer z = coordinate(rows.getString(5));
          if (x == null || y == null || z == null) continue;
          UUID owner = null;
          String uuid = rows.getString(6);
          if (uuid != null && !uuid.isBlank()) {
            try {
              owner = UUID.fromString(uuid);
            } catch (IllegalArgumentException invalid) {
              continue;
            }
            if (!owner.toString().equalsIgnoreCase(uuid)) continue;
          }
          String flag = rows.getString(7);
          boolean restricted =
              flag == null || !("0".equals(flag.trim()) || "false".equalsIgnoreCase(flag.trim()));
          byName.put(key, new Destination(name, world, x, y, z, owner, restricted));
        }
      }
      return new SignWarpSource(
          byName, total - byName.size(), !ownerColumn.equals("NULL"), hasPrivacy);
    }
  }
}
