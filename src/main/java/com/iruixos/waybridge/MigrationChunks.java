package com.iruixos.waybridge;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import org.bukkit.Bukkit;
import org.bukkit.World;

/** One non-generating read at a time. No plugin ticket or synchronous chunk access. */
final class MigrationChunks {
  record Key(UUID world, int x, int z) {}

  interface Step<T> {
    void accept(T item) throws Exception;
  }

  private final WayBridge plugin;
  private long generation;

  MigrationChunks(WayBridge plugin) {
    this.plugin = plugin;
  }

  void stop() {
    generation++;
  }

  <T> void run(
      List<T> items,
      Function<T, Key> key,
      Step<T> step,
      Runnable done,
      Consumer<Exception> failed) {
    final long token = ++generation;
    class Batch implements Runnable {
      int index;

      private boolean live() {
        return plugin.isEnabled() && token == generation;
      }

      @Override
      public void run() {
        if (!live()) return;
        try {
          if (index == items.size()) {
            done.run();
            return;
          }
          Key current = key.apply(items.get(index));
          World world = Bukkit.getWorld(current.world());
          if (world == null)
            throw new IOException("World unavailable for candidate chunk " + current);
          world
              .getChunkAtAsync(current.x(), current.z(), false)
              .whenComplete(
                  (chunk, error) -> {
                    if (!live()) return;
                    Runnable process =
                        () -> {
                          if (!live()) return;
                          try {
                            if (error != null
                                || chunk == null
                                || Bukkit.getWorld(current.world()) != world
                                || !world.isChunkLoaded(current.x(), current.z())) {
                              throw new IOException(
                                  "Saved candidate chunk unavailable: " + current, error);
                            }
                            // All eight steps run synchronously in the load callback. Reacquire
                            // on the next tick if there are more entries in the same chunk.
                            int stop = Math.min(index + 8, items.size());
                            while (index < stop
                                && live()
                                && key.apply(items.get(index)).equals(current)) {
                              step.accept(items.get(index++));
                            }
                            if (live()) Bukkit.getScheduler().runTask(plugin, this);
                          } catch (Exception ex) {
                            failed.accept(ex);
                          }
                        };
                    if (Bukkit.isPrimaryThread()) process.run();
                    else Bukkit.getScheduler().runTask(plugin, process);
                  });
        } catch (Exception ex) {
          failed.accept(ex);
        }
      }
    }
    Bukkit.getScheduler().runTask(plugin, new Batch());
  }
}
