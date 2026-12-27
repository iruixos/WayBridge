package com.iruixos.waybridge;

import static org.junit.Assert.*;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import org.junit.Test;

public class TravelChunksTest {
  @Test
  public void onlyOutdatedTerrainCanRequestAnUpgrade() {
    var flags = new ArrayList<Boolean>();
    for (var state : List.of(ChunkGenerationState.GENERATED, ChunkGenerationState.OUTDATED)) {
      var chunk = new CompletableFuture<String>();
      var loaded =
          TravelChunks.load(
              CompletableFuture.completedFuture(state),
              Runnable::run,
              upgrade -> {
                flags.add(upgrade);
                return chunk;
              });
      assertFalse(loaded.isDone());
      chunk.complete("saved");
      assertEquals("saved", loaded.join());
    }
    assertEquals(List.of(false, true), flags);
  }

  @Test
  public void noLoadForMissingOrPartiallyGeneratedTerrain() {
    for (var state : List.of(ChunkGenerationState.NOT_GENERATED, ChunkGenerationState.PARTIAL)) {
      var result =
          TravelChunks.load(
              CompletableFuture.completedFuture(state),
              Runnable::run,
              upgrade -> {
                throw new AssertionError("Unexpected load for " + state);
              });
      assertNull(result.join());
    }
  }

  @Test
  public void workerCompletionWaitsForMainThreadAndNullDoesNotTriggerGeneration() {
    var main = new ArrayDeque<Runnable>();
    var state = new CompletableFuture<ChunkGenerationState>();
    var flags = new ArrayList<Boolean>();
    var loaded =
        TravelChunks.load(
            state,
            main::add,
            upgrade -> {
              flags.add(upgrade);
              return CompletableFuture.completedFuture(null);
            });
    state.complete(ChunkGenerationState.GENERATED);
    assertTrue(flags.isEmpty());
    assertFalse(loaded.isDone());
    main.remove().run();
    assertNull(loaded.join());
    assertEquals(List.of(false), flags);
  }

  @Test
  public void failedStateLookupPropagatesOnMainThreadWithoutLoading() {
    var main = new ArrayDeque<Runnable>();
    var problem = new IllegalStateException("Unsupported world data");
    var state = new CompletableFuture<ChunkGenerationState>();
    var loaded =
        TravelChunks.load(
            state,
            main::add,
            upgrade -> {
              throw new AssertionError("Unexpected load after a read error");
            });
    state.completeExceptionally(problem);
    assertFalse(loaded.isDone());
    main.remove().run();
    assertSame(problem, assertThrows(CompletionException.class, loaded::join).getCause());
  }
}
