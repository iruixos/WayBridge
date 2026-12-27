package com.iruixos.waybridge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;

/** All requests and Paper chunk-completion callbacks run on the server thread. */
final class ArrivalChunkLoads {
  record Position(UUID world, int x, int z) {}

  private final Map<Position, CompletableFuture<?>> pending = new HashMap<>();

  static List<Position> missing(UUID world, int x, int z, int configuredRadius,
                                BiPredicate<Integer, Integer> loaded) {
    int margin = Math.clamp(configuredRadius, 1, 8) + 1;
    List<Position> result = new ArrayList<>();
    for (int cx = (x - margin) >> 4; cx <= (x + margin) >> 4; cx++) {
      for (int cz = (z - margin) >> 4; cz <= (z + margin) >> 4; cz++) {
        if (!loaded.test(cx, cz)) result.add(new Position(world, cx, cz));
      }
    }
    return result;
  }

  CompletableFuture<Void> load(List<Position> positions,
                               Function<Position, CompletableFuture<?>> request) {
    return load(positions, request, position -> {});
  }

  CompletableFuture<Void> load(List<Position> positions,
                               Function<Position, CompletableFuture<?>> request,
                               Consumer<Position> onLoaded) {
    List<CompletableFuture<?>> loads = new ArrayList<>(positions.size());
    for (Position position : positions) {
      CompletableFuture<?> future = pending.get(position);
      if (future == null || future.isDone()) {
        try {
          future = request.apply(position);
        } catch (RuntimeException failure) {
          // Retain the permit for every read already submitted before this failure.
          loads.add(CompletableFuture.failedFuture(failure));
          break;
        }
        pending.put(position, future);
        CompletableFuture<?> submitted = future;
        future.whenComplete((chunk, failure) -> pending.remove(position, submitted));
      }
      // Each trip retains its own interest, including a read started by a countdown.
      loads.add(future.thenAccept(chunk -> {
        if (chunk != null) onLoaded.accept(position);
      }));
    }
    return CompletableFuture.allOf(loads.toArray(CompletableFuture<?>[]::new));
  }
}
