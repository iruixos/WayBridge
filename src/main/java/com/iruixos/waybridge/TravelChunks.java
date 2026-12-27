package com.iruixos.waybridge;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import org.bukkit.Chunk;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** Load saved terrain for travel without creating missing chunks. */
final class TravelChunks {
    // Only this trip's actual loaded chunks qualify for a final refresh.
    // Plugin tickets would also bring surrounding, potentially absent, chunks
    // to FULL on Paper 26.4.1. Never force-load the surrounding area.
    private record Position(int x, int z) {}

    final class Trip {
        private final World world;
        private final UUID worldId;
        private final Set<Position> available = new HashSet<>();

        private Trip(World world) {
            this.world = world;
            this.worldId = world.getUID();
        }

        boolean rememberIfLoaded(int x, int z) {
            if (!world.isChunkLoaded(x, z)) return false;
            remember(x, z);
            return true;
        }

        void remember(int x, int z) {
            available.add(new Position(x, z));
        }

        void finish(CompletableFuture<Void> reads, BooleanSupplier current, Consumer<Throwable> commit) {
            // Leave the original move or sign event before teleporting.
            reads.whenComplete((unused, failure) -> {
                if (plugin.isEnabled()) {
                    plugin.getServer().getScheduler().runTaskLater(plugin,
                            () -> { if (current.getAsBoolean()) validate(failure, commit); }, 1L);
                }
            });
        }

        private void validate(Throwable failure, Consumer<Throwable> commit) {
            if (failure != null) {
                commit.accept(failure);
                return;
            }
            if (plugin.getServer().getWorld(worldId) != world) {
                commit.accept(new IllegalStateException("Destination world unloaded"));
                return;
            }
            CompletableFuture<Void> ready;
            try {
                ready = refresh();
            } catch (RuntimeException error) {
                commit.accept(error);
                return;
            }
            // Paper completes these loads on the server thread. Revalidate
            // the trip immediately, without another scheduling gap.
            ready.whenComplete((ignored, error) -> {
                if (!plugin.isEnabled()) return;
                if (plugin.getServer().getWorld(worldId) != world) {
                    commit.accept(new IllegalStateException("Destination world changed during refresh"));
                } else commit.accept(error);
            });
        }

        private CompletableFuture<Void> refresh() {
            var expired = available.stream().filter(p -> !world.isChunkLoaded(p.x(), p.z())).toList();
            if (expired.isEmpty()) return CompletableFuture.completedFuture(null);
            return CompletableFuture.allOf(expired.stream()
                    .map(p -> world.getChunkAtAsync(p.x(), p.z(), false))
                    .toArray(CompletableFuture[]::new));
        }
    }

    private final Plugin plugin;
    private long lastWarning;

    TravelChunks(Plugin plugin) {
        this.plugin = plugin;
    }

    Trip begin(World world) {
        return new Trip(world);
    }

    void warnUnavailable(String destination, Throwable failure) {
        long now = System.nanoTime();
        if (lastWarning != 0 && now - lastWarning < TimeUnit.SECONDS.toNanos(30)) return;
        lastWarning = now;
        plugin.getLogger().warning("Could not load saved terrain for " + destination
                + (failure == null ? " after rechecking. Check the destination world data." : ". " + failure));
    }

    CompletableFuture<Chunk> load(World world, int x, int z) {
        var server = plugin.getServer();
        var id = world.getUID();
        // Check first. A non-generating load of a 26.3 chunk can return null
        // and leave it temporarily classified as PARTIAL on build 88.
        return load(world.getChunkGenerationStateAsync(x, z),
                server.getScheduler().getMainThreadExecutor(plugin), upgrade -> {
                    if (!plugin.isEnabled() || server.getWorld(id) != world) {
                        return CompletableFuture.completedFuture(null);
                    }
                    return world.getChunkAtAsync(x, z, upgrade);
                });
    }

    static <T> CompletableFuture<T> load(CompletableFuture<ChunkGenerationState> state,
                                         Executor main, Function<Boolean, CompletableFuture<T>> request) {
        // The state lookup can finish on an I/O worker. Dispatch failures as
        // well as successes on the server thread for the travel bookkeeping.
        return state.handleAsync((result, failure) -> {
            if (failure != null) throw new CompletionException(failure);
            return switch (result) {
                case OUTDATED -> request.apply(true);
                case GENERATED -> request.apply(false);
                case PARTIAL, NOT_GENERATED -> CompletableFuture.<T>completedFuture(null);
            };
        }, main).thenCompose(Function.identity());
    }
}
