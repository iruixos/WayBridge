package com.iruixos.waybridge;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.NavigableSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.bukkit.util.BoundingBox;

/** Main-thread index of committed registrations. Range views visit only populated chunks. */
final class SignAreas {
  // A block position is unique in a chunk. The cursor stays valid even if the
  // preceding sign is removed between ticks. No live iterators escape this class.
  private static final Comparator<Store.Entry> BY_POSITION =
      Comparator.comparingInt(Store.Entry::y)
          .thenComparingInt(Store.Entry::x)
          .thenComparingInt(Store.Entry::z);
  private final Map<UUID, NavigableMap<Integer, NavigableMap<Integer, NavigableSet<Store.Entry>>>>
      worlds = new HashMap<>();

  void update(Store.Entry sign, boolean add) {
    int cx = sign.x() >> 4, cz = sign.z() >> 4;
    if (add) {
      worlds
          .computeIfAbsent(sign.world(), k -> new TreeMap<>())
          .computeIfAbsent(cx, k -> new TreeMap<>())
          .computeIfAbsent(cz, k -> new TreeSet<>(BY_POSITION))
          .add(sign);
      return;
    }
    var columns = worlds.get(sign.world());
    var rows = columns.get(cx);
    var signs = rows.get(cz);
    signs.remove(sign);
    if (signs.isEmpty()) rows.remove(cz);
    if (rows.isEmpty()) columns.remove(cx);
    if (columns.isEmpty()) worlds.remove(sign.world());
  }

  private NavigableSet<Store.Entry> chunkSigns(UUID world, int cx, int cz) {
    var columns = worlds.get(world);
    var rows = columns == null ? null : columns.get(cx);
    return rows == null ? null : rows.get(cz);
  }

  boolean hasSigns(UUID world, int cx, int cz) {
    return chunkSigns(world, cx, cz) != null;
  }

  List<Store.Entry> page(UUID world, int cx, int cz, Store.Entry after, int limit) {
    var entries = chunkSigns(world, cx, cz);
    if (entries == null || limit <= 0) return List.of();
    var result = new ArrayList<Store.Entry>(Math.min(limit, entries.size()));
    for (var entry : after == null ? entries : entries.tailSet(after, false)) {
      result.add(entry);
      if (result.size() == limit) break;
    }
    return result;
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
          if (s.x() > minX
              && s.x() < maxX
              && s.y() > minY
              && s.y() < maxY
              && s.z() > minZ
              && s.z() < maxZ) return true;
    return false;
  }

  private static int chunk(double coordinate) {
    return (int) Math.floor(coordinate) >> 4;
  }
}
