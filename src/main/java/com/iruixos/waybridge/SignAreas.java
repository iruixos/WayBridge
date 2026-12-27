package com.iruixos.waybridge;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.bukkit.util.BoundingBox;

/** Main-thread index of committed registrations. Range views visit only populated chunks. */
final class SignAreas {
  private final Map<UUID, NavigableMap<Integer, NavigableMap<Integer, Set<Store.Entry>>>> worlds = new HashMap<>();

  void update(Store.Entry sign, boolean add) {
    int cx = sign.x() >> 4, cz = sign.z() >> 4;
    if (add) {
      worlds.computeIfAbsent(sign.world(), k -> new TreeMap<>())
          .computeIfAbsent(cx, k -> new TreeMap<>())
          .computeIfAbsent(cz, k -> new HashSet<>()).add(sign);
      return;
    }
    var columns = worlds.get(sign.world());
    var rows = columns.get(cx);
    var signs = rows.get(cz);
    // The database deletes by coordinate and kind, independent of the caller's metadata.
    signs.removeIf(e -> e.x() == sign.x() && e.y() == sign.y() && e.z() == sign.z());
    if (signs.isEmpty()) rows.remove(cz);
    if (rows.isEmpty()) columns.remove(cx);
    if (columns.isEmpty()) worlds.remove(sign.world());
  }

  boolean hasSigns(UUID world, int cx, int cz) {
    var columns = worlds.get(world);
    var rows = columns == null ? null : columns.get(cx);
    return rows != null && rows.containsKey(cz);
  }

  boolean overlaps(UUID world, BoundingBox box) {
    var columns = worlds.get(world);
    if (columns == null) return false;
    double minX = box.getMinX() - 2, maxX = box.getMaxX() + 1;
    double minY = box.getMinY() - 2, maxY = box.getMaxY() + 1;
    double minZ = box.getMinZ() - 2, maxZ = box.getMaxZ() + 1;
    int firstZ = chunk(minZ), lastZ = chunk(maxZ);
    for (var rows : columns.subMap(chunk(minX), true, chunk(maxX), true).values())
      for (var signs : rows.subMap(firstZ, true, lastZ, true).values())
        for (var s : signs)
          if (s.x() > minX && s.x() < maxX && s.y() > minY && s.y() < maxY && s.z() > minZ && s.z() < maxZ)
            return true;
    return false;
  }

  private static int chunk(double coordinate) {
    return (int)Math.floor(coordinate) >> 4;
  }
}
