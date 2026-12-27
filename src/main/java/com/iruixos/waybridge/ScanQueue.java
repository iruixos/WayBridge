package com.iruixos.waybridge;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.BitSet;
import java.util.Collection;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Compact read-only region enumeration. No Bukkit objects cross onto the I/O worker. */
final class ScanQueue {
  record Folder(UUID world, Path region) {}

  record Position(UUID world, int x, int z) {}

  private record Region(UUID world, int baseX, int baseZ, BitSet slots) {}

  private static final Pattern FILE = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");
  private final ArrayDeque<Region> regions = new ArrayDeque<>();
  private final ArrayDeque<Position> loaded = new ArrayDeque<>();
  private long total;
  private int failures;

  void addLoaded(UUID world, int x, int z) {
    loaded.addLast(new Position(world, x, z));
    total++;
  }

  boolean isEmpty() {
    return loaded.isEmpty() && regions.isEmpty();
  }

  long total() {
    return total;
  }

  int failures() {
    return failures;
  }

  Position remove() {
    if (!loaded.isEmpty()) return loaded.removeFirst();
    Region region = regions.getFirst();
    int slot = region.slots().nextSetBit(0);
    region.slots().clear(slot);
    if (region.slots().isEmpty()) regions.removeFirst();
    return new Position(region.world(), region.baseX() + (slot & 31), region.baseZ() + (slot >> 5));
  }

  static ScanQueue enumerate(
      Collection<Folder> folders, BooleanSupplier cancelled, Consumer<String> warn) {
    var queue = new ScanQueue();
    for (Folder folder : folders) {
      if (cancelled.getAsBoolean()) break;
      if (Files.notExists(folder.region())) continue;
      try (var paths = Files.list(folder.region())) {
        var files = paths.iterator();
        while (!cancelled.getAsBoolean() && files.hasNext()) {
          Path path = files.next();
          var match = FILE.matcher(path.getFileName().toString());
          if (!match.matches()) continue;
          try (var input = Files.newInputStream(path)) {
            int baseX = Math.multiplyExact(Integer.parseInt(match.group(1)), 32);
            int baseZ = Math.multiplyExact(Integer.parseInt(match.group(2)), 32);
            ByteBuffer header = ByteBuffer.wrap(input.readNBytes(4096));
            if (header.remaining() != 4096) throw new IOException("Incomplete region header");
            var slots = new BitSet(1024);
            for (int slot = 0; slot < 1024; slot++) {
              int location = header.getInt();
              if ((location >>> 8) >= 2 && (location & 255) != 0) slots.set(slot);
            }
            if (!slots.isEmpty()) {
              queue.regions.addLast(new Region(folder.world(), baseX, baseZ, slots));
              queue.total += slots.cardinality();
            }
          } catch (IOException | NumberFormatException | ArithmeticException ex) {
            queue.failures++;
            warn.accept("Cannot inspect region " + path + " (" + ex.getMessage() + ")");
          }
        }
      } catch (IOException | UncheckedIOException ex) {
        queue.failures++;
        warn.accept("Cannot list " + folder.region() + " (" + ex.getMessage() + ")");
      }
    }
    return queue;
  }
}
