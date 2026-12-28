package com.iruixos.waybridge;

import static org.junit.Assert.*;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.plugin.SimpleServicesManager;
import org.junit.Test;

public class TravelPreparationTest {
  private final UUID world = UUID.randomUUID();
  private final ArrivalChunkLoads.Position first = new ArrivalChunkLoads.Position(world, -1, 2);
  private final ArrivalChunkLoads.Position second = new ArrivalChunkLoads.Position(world, 0, 2);
  private final ArrivalChunkLoads loads = new ArrivalChunkLoads();

  @Test
  public void skipsLoadedChunksAndCapsFootprintIncludingNegativeCoordinates() {
    assertTrue(ArrivalChunkLoads.missing(world, -8, -8, 5, (x, z) -> true).isEmpty());
    var missing = ArrivalChunkLoads.missing(world, -8, -8, 100, (x, z) -> x == -1 && z == -1);
    assertEquals(8, missing.size());
    assertTrue(missing.contains(new ArrivalChunkLoads.Position(world, -2, -2)));
    assertTrue(missing.contains(new ArrivalChunkLoads.Position(world, 0, 0)));
    assertFalse(missing.contains(new ArrivalChunkLoads.Position(world, -1, -1)));
  }

  @Test
  public void includesTheSecondExitStepBeyondTheSearchRadius() {
    assertEquals(
        List.of(new ArrivalChunkLoads.Position(world, 1, 0)),
        ArrivalChunkLoads.missing(world, 9, 8, 5, (x, z) -> x == 0));
    assertEquals(
        List.of(new ArrivalChunkLoads.Position(world, -1, 0)),
        ArrivalChunkLoads.missing(world, 6, 8, 5, (x, z) -> x == 0));
  }

  @Test
  public void departureSharesOutstandingReadsThenRetriesNewlyMissingChunks() {
    CompletableFuture<String> read = new CompletableFuture<>();
    var preparation = loads.load(List.of(first), pos -> read);
    var departure =
        loads.load(
            List.of(first, second),
            pos -> {
              assertEquals(second, pos);
              return CompletableFuture.completedFuture("another chunk");
            });
    assertFalse(preparation.isDone());
    assertFalse(departure.isDone());
    read.complete(null); // Paper returns null for a missing, ungenerated chunk.
    departure.join();
    AtomicInteger retried = new AtomicInteger();
    loads
        .load(
            List.of(first),
            pos -> {
              retried.incrementAndGet();
              return CompletableFuture.completedFuture(null);
            })
        .join();
    assertEquals(1, retried.get());
  }

  @Test
  public void aSharedReadNotifiesEachTripOnlyForAnActualChunk() {
    var pending = new CompletableFuture<String>();
    var preparation = loads.load(List.of(first), pos -> pending);
    var received = new java.util.ArrayList<ArrivalChunkLoads.Position>();
    var departure =
        loads.load(
            List.of(first, second),
            pos -> {
              assertEquals(second, pos);
              return CompletableFuture.completedFuture(null);
            },
            received::add);
    assertTrue(received.isEmpty());
    assertFalse(departure.isDone());
    pending.complete("existing chunk");
    assertTrue(preparation.isDone());
    departure.join();
    assertEquals(List.of(first), received);
  }

  @Test
  public void distinguishesWorldsEvenWithIdenticalChunkCoordinates() {
    var read = new CompletableFuture<>();
    loads.load(List.of(first), pos -> read);
    var other = new ArrivalChunkLoads.Position(UUID.randomUUID(), first.x(), first.z());
    assertTrue(loads.load(List.of(other), pos -> CompletableFuture.completedFuture(null)).isDone());
    assertFalse(read.isDone());
  }

  @Test
  public void failedReadIsNeverCachedAtDeparture() {
    var read = new CompletableFuture<>();
    var preparation = loads.load(List.of(first), pos -> read);
    read.completeExceptionally(new IllegalStateException("world unavailable"));
    assertThrows(CompletionException.class, preparation::join);
    assertTrue(loads.load(List.of(first), pos -> CompletableFuture.completedFuture(null)).isDone());
  }

  @Test
  public void absentOrBusyProviderLeavesDepartureIndependent() throws Exception {
    var busy = new Admission(false);
    new SuperintendentTravel(AdmissionService.class)
        .prepare(
            services(null),
            () -> {
              throw new AssertionError("No provider");
            });
    new SuperintendentTravel(AdmissionService.class)
        .prepare(
            services(busy),
            () -> {
              throw new AssertionError("Busy provider");
            });
    assertEquals(0, busy.releases);
    assertTrue(loads.load(List.of(first), pos -> CompletableFuture.completedFuture(null)).isDone());
  }

  @Test
  public void permitRemainsHeldUntilOutstandingReadsSettleAfterPartialFailure() throws Exception {
    var service = new Admission(true);
    var read = new CompletableFuture<>();
    new SuperintendentTravel(AdmissionService.class)
        .prepare(
            services(service),
            () ->
                loads.load(
                    List.of(first, second),
                    pos -> {
                      if (pos.equals(first)) return read;
                      throw new IllegalStateException("World unloading");
                    }));
    // A countdown may end or be cancelled while its earlier request still runs.
    assertEquals(0, service.releases);
    read.completeExceptionally(new IllegalStateException("Chunk unavailable"));
    assertEquals(1, service.releases);
  }

  @Test
  public void immediateCompletionAndStartFailureEachReleaseTheirOwnPermit() throws Exception {
    var service = new Admission(true);
    new SuperintendentTravel(AdmissionService.class)
        .prepare(services(service), () -> CompletableFuture.completedFuture(null));
    assertEquals(1, service.releases);
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new SuperintendentTravel(AdmissionService.class)
                .prepare(
                    services(service),
                    () -> {
                      throw new IllegalArgumentException("Cannot start");
                    }));
    assertEquals(2, service.releases);
    assertThrows(
        java.sql.SQLException.class,
        () ->
            new SuperintendentTravel(AdmissionService.class)
                .prepare(
                    services(service),
                    () -> {
                      throw new java.sql.SQLException("Could not verify trip access");
                    }));
    assertEquals(3, service.releases);
  }

  private static SimpleServicesManager services(AdmissionService provider) {
    return new SimpleServicesManager() {
      @Override
      public <T> T load(Class<T> type) {
        assertEquals(AdmissionService.class, type);
        return type.cast(provider);
      }
    };
  }

  public interface AdmissionService {
    Optional<Permit> tryAcquireTravelPreparation();

    interface Permit extends AutoCloseable {
      @Override
      void close();
    }
  }

  @Test
  public void incompatibleServiceIsRejectedBeforeStartingWork() {
    assertThrows(NoSuchMethodException.class, () -> new SuperintendentTravel(Runnable.class));
  }

  private static final class Admission implements AdmissionService {
    final boolean admit;
    int releases;

    Admission(boolean admit) {
      this.admit = admit;
    }

    @Override
    public Optional<Permit> tryAcquireTravelPreparation() {
      return admit ? Optional.of(() -> releases++) : Optional.empty();
    }
  }
}
