package com.iruixos.waybridge;

import static com.iruixos.waybridge.WayBridge.netherRoof;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.scheduler.BukkitTask;

/** Owns a player's trip from the first click through the final Paper teleport event. */
final class WarpTravel implements Listener {
  private final WayBridge plugin;
  private final Store store;
  private final SignReconciliationService reconciliation;

  WarpTravel(WayBridge plugin, Store store, SignReconciliationService reconciliation) {
    this.plugin = plugin;
    this.store = store;
    this.reconciliation = reconciliation;
    this.travelChunks = new TravelChunks(plugin);
    this.search = new ArrivalSearch(NexoraGates.bind(plugin));
  }

  private final TravelChunks travelChunks;
  private final ArrivalChunkLoads arrivalChunks = new ArrivalChunkLoads();
  private org.bukkit.plugin.Plugin travelProvider;
  private SuperintendentTravel coordinator;
  private boolean warnedTravelPreparation;
  private final Map<UUID, PendingTeleport> pendingTeleports = new HashMap<>();

  // A player has at most one countdown/chunk-load/teleport operation in flight.
  // Compare each Flight by identity so even a new trip from the same block invalidates old
  // callbacks.
  private record Flight(Location origin) {}

  private final Map<UUID, Flight> activeTeleports = new HashMap<>();

  private record Submission(Flight token, Store.Trip route, ArrivalSearch.Landing landing) {}

  // Only populated during the synchronous call to Player.teleport. Nested events can
  // invalidate a trip, so the original intent must survive until that call returns.
  private final Map<UUID, Submission> submissions = new HashMap<>();

  private static final class PendingTeleport {
    final Location origin;
    final Store.Trip route;
    BukkitTask task;
    int remaining;

    PendingTeleport(Location origin, Store.Trip route, int remaining) {
      this.origin = origin;
      this.route = route;
      this.remaining = remaining;
    }
  }

  private final Map<UUID, Long> cooldown = new HashMap<>();

  void quit(UUID id) {
    invalidateTeleport(id);
    cancelCountdown(id, null);
  }

  void close() {
    activeTeleports.clear();
    submissions.clear();
    for (UUID id : new ArrayList<>(pendingTeleports.keySet())) cancelCountdown(id, null);
    cooldown.clear();
    travelProvider = null;
    coordinator = null;
  }

  void expire(long now) {
    long duration = teleportCooldownMillis();
    cooldown.values().removeIf(last -> now - last >= duration);
  }

  private long teleportCooldownMillis() {
    return java.util.concurrent.TimeUnit.SECONDS.toMillis(
        Math.max(0L, plugin.getConfig().getLong("teleport-cooldown-seconds", 3)));
  }

  private final ArrivalSearch search;

  Location safeArrival(Location sign) {
    var landing = findLanding(sign);
    return landing == null ? null : landing.location();
  }

  private ArrivalSearch.Landing findLanding(Location sign) {
    return search.find(
        sign,
        plugin.getConfig().getInt("teleport.safe-arrival.horizontal-radius", 5),
        plugin.getConfig().getInt("teleport.safe-arrival.vertical-radius", 8));
  }

  private List<ArrivalChunkLoads.Position> missingArrivalChunks(
      Location target, TravelChunks.Trip trip) {
    World world = target.getWorld();
    int radius = plugin.getConfig().getInt("teleport.safe-arrival.horizontal-radius", 5);
    return ArrivalChunkLoads.missing(
        world.getUID(),
        target.getBlockX(),
        target.getBlockZ(),
        radius,
        trip == null ? world::isChunkLoaded : trip::rememberIfLoaded);
  }

  private CompletableFuture<Void> loadArrivalChunks(
      World world, List<ArrivalChunkLoads.Position> missing, TravelChunks.Trip trip) {
    return arrivalChunks.load(
        missing,
        position ->
            travelChunks
                .load(world, position.x(), position.z())
                .exceptionally(
                    error -> {
                      travelChunks.warnUnavailable(position.toString(), error);
                      return null;
                    }),
        position -> {
          if (trip != null) trip.remember(position.x(), position.z());
        });
  }

  private void prepareCountdownDestination(Player player, PendingTeleport pending) {
    var provider = plugin.getServer().getPluginManager().getPlugin("Superintendent");
    if (provider == null || !provider.isEnabled()) return;
    if (pendingTeleports.get(player.getUniqueId()) != pending) return;
    try {
      Location target = pending.route.target().location();
      if (target == null || netherRoof(target.getWorld(), target.getBlockY())) return;
      var missing = missingArrivalChunks(target, null);
      if (missing.isEmpty()) return;
      // Read the route from SQLite only after the coordinator admits this optional trip.
      if (travelProvider != provider) {
        coordinator = SuperintendentTravel.bind(provider);
        travelProvider = provider;
      }
      coordinator.prepare(
          plugin.getServer().getServicesManager(),
          () -> {
            if (!routeUsable(player, pending.route)) return CompletableFuture.completedFuture(null);
            return loadArrivalChunks(target.getWorld(), missing, null);
          });
    } catch (LinkageError
        | ReflectiveOperationException
        | SQLException
        | RuntimeException failure) {
      if (!warnedTravelPreparation) {
        warnedTravelPreparation = true;
        plugin.getLogger().warning("Skipping optional countdown preparation: " + failure);
      }
    }
  }

  // A matching name is only a hint: never grant access or reconnect on name alone.
  private void missingWarpMessage(Player player, Store.Entry warp) throws SQLException {
    Store.Entry replacement = store.target(warp.name());
    if (replacement != null
        && !store.validLink(warp, replacement)
        && replacement.owner().equals(warp.targetOwner())
        && (warp.owner().equals(player.getUniqueId())
            || replacement.owner().equals(player.getUniqueId())
            || plugin.admin(player))
        && (store.allowed(replacement, player.getUniqueId()) || plugin.admin(player))
        && plugin.region(player, warp.location())) {
      player.sendMessage(
          Component.text("[WayBridge]: ", NamedTextColor.AQUA)
              .append(Component.text("A WarpTarget named ", NamedTextColor.WHITE))
              .append(Component.text("\"" + replacement.name() + "\"", NamedTextColor.DARK_PURPLE))
              .append(
                  Component.text(
                      " is registered, but this Warp sign is not linked to it.",
                      NamedTextColor.WHITE)));
      player.sendMessage(
          Component.text("[WayBridge]: ", NamedTextColor.AQUA)
              .append(Component.text("Use ", NamedTextColor.WHITE))
              .append(
                  Component.text("/waybridge relink", NamedTextColor.GREEN)
                      .clickEvent(ClickEvent.runCommand("/waybridge relink"))
                      .hoverEvent(
                          net.kyori.adventure.text.event.HoverEvent.showText(
                              Component.text("Click to begin relinking"))))
              .append(
                  Component.text(
                      " and left-click this sign to reconnect it.", NamedTextColor.WHITE)));
    } else {
      player.sendMessage("§cThis warp's target is missing.");
    }
  }

  void start(Player player, Store.Entry source) {
    if (!player.hasPermission("waybridge.use")) {
      player.sendMessage("§cNo permission to use WayBridge.");
      return;
    }
    Long last = cooldown.get(player.getUniqueId());
    if (last != null && System.currentTimeMillis() - last < teleportCooldownMillis()) return;
    try {
      if (activeTeleports.containsKey(player.getUniqueId())
          || pendingTeleports.containsKey(player.getUniqueId())
          || submissions.containsKey(player.getUniqueId())) {
        player.sendMessage("§eYou already have a teleport pending.");
        return;
      }
      Store.Entry target = store.cachedTarget(source.name());
      Store.Trip route = store.captureTrip(source, target);
      if (route == null) {
        missingWarpMessage(player, source);
        plugin.enqueueSign(source);
        return;
      }
      if (!plugin.admin(player) && !store.allowed(target, player.getUniqueId())) {
        player.sendMessage("§cYou do not have permission to use this private WarpTarget.");
        return;
      }
      if (plugin.getConfig().getBoolean("teleport.countdown.enabled", true)
          && plugin.getConfig().getInt("teleport.countdown.seconds", 5) > 0) {
        beginCountdown(player, route);
      } else {
        performTeleport(player, route);
      }
    } catch (SQLException ex) {
      plugin.error(ex);
      player.sendMessage("§cWarp lookup failed.");
    }
  }

  private void beginCountdown(Player player, Store.Trip route) {
    int seconds =
        Math.max(1, Math.min(3600, plugin.getConfig().getInt("teleport.countdown.seconds", 5)));
    UUID id = player.getUniqueId();
    PendingTeleport pending = new PendingTeleport(player.getLocation().clone(), route, seconds);
    pendingTeleports.put(id, pending);
    showCountdown(player, seconds);
    plugin.countdownClick(player);
    if (seconds == 1) prepareCountdownDestination(player, pending);
    pending.task =
        Bukkit.getScheduler()
            .runTaskTimer(
                plugin,
                () -> {
                  if (pendingTeleports.get(id) != pending) return;
                  if (!player.isOnline() || player.isDead()) {
                    cancelCountdown(id, null);
                    return;
                  }
                  if (plugin.getConfig().getBoolean("teleport.countdown.cancel-on-movement", true)
                      && moved(pending.origin, player.getLocation())) {
                    cancelCountdown(id, player, "§cTeleport cancelled: you moved.");
                    return;
                  }
                  pending.remaining--;
                  if (pending.remaining <= 0) {
                    cancelCountdown(id, null);
                    performTeleport(player, pending.route);
                  } else {
                    showCountdown(player, pending.remaining);
                    plugin.countdownClick(player);
                    if (pending.remaining == 1) prepareCountdownDestination(player, pending);
                  }
                },
                20L,
                20L);
  }

  private boolean moved(Location original, Location current) {
    return original.getWorld() != current.getWorld()
        || Math.abs(original.getX() - current.getX()) > 0.05
        || Math.abs(original.getY() - current.getY()) > 0.05
        || Math.abs(original.getZ() - current.getZ()) > 0.05;
  }

  private void showCountdown(Player player, int seconds) {
    if (plugin.getConfig().getBoolean("teleport.countdown.show-title", true)) {
      player.showTitle(
          Title.title(
              Component.text("Teleporting...", NamedTextColor.GREEN),
              Component.text(
                  "Please wait " + seconds + " second" + (seconds == 1 ? "" : "s"),
                  NamedTextColor.GRAY),
              Title.Times.times(Duration.ZERO, Duration.ofMillis(1200), Duration.ZERO)));
    }
    if (plugin.getConfig().getBoolean("teleport.countdown.show-actionbar", true))
      player.sendActionBar(
          Component.text(
              "Teleporting in " + seconds + " second" + (seconds == 1 ? "" : "s") + "...",
              NamedTextColor.GREEN));
  }

  private void cancelCountdown(UUID id, Player player, String message) {
    PendingTeleport pending = pendingTeleports.remove(id);
    if (pending == null) return;
    if (pending.task != null) pending.task.cancel();
    if (player != null && player.isOnline()) {
      if (plugin.getConfig().getBoolean("teleport.countdown.show-title", true)) player.clearTitle();
      if (plugin.getConfig().getBoolean("teleport.countdown.show-actionbar", true))
        player.sendActionBar(Component.empty());
      if (message != null) player.sendMessage(message);
    }
  }

  private void cancelCountdown(UUID id, Player player) {
    cancelCountdown(id, player, null);
  }

  private void invalidateTeleport(UUID playerId) {
    activeTeleports.remove(playerId);
  }

  private boolean currentTeleport(Player player, Flight token) {
    return plugin.isEnabled()
        && player.isOnline()
        && !player.isDead()
        && token == activeTeleports.get(player.getUniqueId());
  }

  private void failTeleport(Player player, Flight token, String message) {
    if (!currentTeleport(player, token)) return;
    invalidateTeleport(player.getUniqueId());
    player.sendMessage(message);
  }

  private boolean routeUsable(Player player, Store.Trip trip) throws SQLException {
    return store.matchesTrip(trip)
        && !plugin.heldForMigration(trip.source())
        && !plugin.heldForMigration(trip.target())
        && reconciliation.classify(trip.source()) == SignReconciliationService.Condition.VALID
        && player.hasPermission("waybridge.use")
        && (plugin.admin(player) || store.allowed(trip.target(), player.getUniqueId()));
  }

  private void performTeleport(Player player, Store.Trip trip) {
    if (!player.isOnline() || player.isDead()) return;
    UUID playerId = player.getUniqueId();
    if (activeTeleports.containsKey(playerId) || submissions.containsKey(playerId)) {
      player.sendMessage("§eYou already have a teleport pending.");
      return;
    }
    Flight token = new Flight(player.getLocation());
    try {
      if (!routeUsable(player, trip)) {
        player.sendMessage("§cThe Warp, WarpTarget or your access has changed.");
        return;
      }
      Location destination = trip.target().location();
      if (destination == null || netherRoof(destination.getWorld(), destination.getBlockY())) {
        player.sendMessage("§cWarpTarget unavailable.");
        return;
      }
      activeTeleports.put(playerId, token);
      loadForDeparture(player, trip, destination, token, true);
    } catch (SQLException | RuntimeException ex) {
      invalidateTeleport(playerId);
      plugin.error(ex);
      player.sendMessage("§cWarp lookup failed.");
    }
  }

  private void loadForDeparture(
      Player player, Store.Trip trip, Location destination, Flight token, boolean recheck) {
    var chunks = travelChunks.begin(destination.getWorld());
    var reads =
        loadArrivalChunks(
            destination.getWorld(), missingArrivalChunks(destination, chunks), chunks);
    chunks.finish(
        reads,
        () -> currentTeleport(player, token),
        failure -> finishTeleport(player, trip, destination, token, recheck, failure));
  }

  private void finishTeleport(
      Player player,
      Store.Trip trip,
      Location destination,
      Flight token,
      boolean recheck,
      Throwable failure) {
    if (!currentTeleport(player, token)) return;
    UUID playerId = player.getUniqueId();
    try {
      if (!routeUsable(player, trip)) {
        failTeleport(player, token, "§cThe Warp, WarpTarget or your access has changed.");
        return;
      }
      Location origin = token.origin();
      if (plugin.getConfig().getBoolean("teleport.countdown.cancel-on-movement", true)
          && moved(origin, player.getLocation())) {
        failTeleport(player, token, "§cTeleport cancelled: you moved.");
        return;
      }
      if (failure != null || !destination.isChunkLoaded()) {
        // During a neighbouring upgrade a saved chunk can briefly appear partial.
        if (failure == null && recheck) {
          loadForDeparture(player, trip, destination, token, false);
          return;
        }
        var target = trip.target();
        travelChunks.warnUnavailable(
            "WarpTarget in world "
                + target.world()
                + " at chunk "
                + (target.x() >> 4)
                + ", "
                + (target.z() >> 4),
            failure);
        failTeleport(player, token, "§cCould not load the destination chunk.");
        return;
      }
      if (reconciliation.classify(trip.target()) != SignReconciliationService.Condition.VALID) {
        failTeleport(player, token, "§cThe Warp, WarpTarget or your access has changed.");
        return;
      }
      var landing = findLanding(destination);
      if (landing == null && recheck && !missingArrivalChunks(destination, null).isEmpty()) {
        loadForDeparture(player, trip, destination, token, false);
        return;
      }
      if (!search.stillSafe(landing)) {
        failTeleport(player, token, "§cNo safe landing was found in front of this WarpTarget.");
        plugin.effect(player.getLocation(), "failure");
        return;
      }
      // Candidate chunks are loaded. Commit now on the main thread so there
      // is no second asynchronous interval after the final identity check.
      Location departure = player.getLocation().clone();
      Location arrival = landing.location();
      boolean ok;
      submissions.put(playerId, new Submission(token, trip, landing));
      try {
        ok = player.teleport(arrival.clone(), PlayerTeleportEvent.TeleportCause.PLUGIN);
      } finally {
        submissions.remove(playerId);
      }
      if (!currentTeleport(player, token)) return;
      invalidateTeleport(playerId);
      if (!ok || !sameDestination(arrival, player.getLocation())) {
        player.sendMessage("§cTeleport cancelled or redirected.");
        return;
      }
      cooldown.put(playerId, System.currentTimeMillis());
      plugin.effect(departure, "teleport-departure");
      plugin.effect(player.getLocation(), "teleport-arrival");
    } catch (SQLException | RuntimeException ex) {
      plugin.getLogger().warning("Warp travel failed: " + ex.getMessage());
      failTeleport(player, token, "§cTeleportation could not be completed.");
    }
  }

  private boolean submitted(UUID id, Location to) {
    Submission submission = submissions.get(id);
    return submission != null && sameDestination(submission.landing().location(), to);
  }

  // A listener can change the destination, terrain, permissions or route while
  // Bukkit is dispatching the teleport. Reject a changed trip before Paper moves
  // the player. Do not interfere with teleports outside our own submission.
  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void validateDeparture(PlayerTeleportEvent event) {
    if (submissions.isEmpty() || event.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN)
      return;
    Player player = event.getPlayer();
    Submission sent = submissions.get(player.getUniqueId());
    if (sent == null) return;
    try {
      if (currentTeleport(player, sent.token())
          && sameDestination(sent.landing().location(), event.getTo())
          && routeUsable(player, sent.route())
          && reconciliation.classify(sent.route().target())
              == SignReconciliationService.Condition.VALID
          && search.stillSafe(sent.landing())) return;
    } catch (SQLException | RuntimeException ex) {
      plugin.getLogger().warning("Could not revalidate departure: " + ex.getMessage());
    }
    event.setCancelled(true);
  }

  private static boolean sameDestination(Location a, Location b) {
    return a != null && b != null && a.getWorld() == b.getWorld() && a.distanceSquared(b) < 1.0e-8;
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void countdownMove(PlayerMoveEvent event) {
    if (pendingTeleports.isEmpty() && activeTeleports.isEmpty()) return;
    if (!plugin.getConfig().getBoolean("teleport.countdown.cancel-on-movement", true)) return;
    UUID id = event.getPlayer().getUniqueId();
    PendingTeleport pending = pendingTeleports.get(id);
    if (pending != null && event.getTo() != null && moved(pending.origin, event.getTo()))
      cancelCountdown(id, event.getPlayer(), "§cTeleport cancelled: you moved.");
    Flight flight = activeTeleports.get(id);
    Location origin = flight == null ? null : flight.origin();
    if (origin != null
        && event.getTo() != null
        && moved(origin, event.getTo())
        && !submitted(id, event.getTo())) {
      invalidateTeleport(id);
      event.getPlayer().sendMessage("§cTeleport cancelled: you moved.");
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void countdownDamage(EntityDamageEvent event) {
    if (pendingTeleports.isEmpty() && activeTeleports.isEmpty()) return;
    if (event.getEntity() instanceof Player player
        && plugin.getConfig().getBoolean("teleport.countdown.cancel-on-damage", true)) {
      cancelCountdown(player.getUniqueId(), player, "§cTeleport cancelled: you took damage.");
      if (activeTeleports.containsKey(player.getUniqueId())) {
        invalidateTeleport(player.getUniqueId());
        player.sendMessage("§cTeleport cancelled: you took damage.");
      }
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void countdownDeath(PlayerDeathEvent event) {
    invalidateTeleport(event.getEntity().getUniqueId());
    cancelCountdown(event.getEntity().getUniqueId(), null);
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void countdownOtherTeleport(PlayerTeleportEvent event) {
    // Do not let a countdown complete after another plugin teleports the player.
    if (pendingTeleports.containsKey(event.getPlayer().getUniqueId()))
      cancelCountdown(
          event.getPlayer().getUniqueId(),
          event.getPlayer(),
          "§cTeleport cancelled: your location changed.");
    UUID id = event.getPlayer().getUniqueId();
    if (activeTeleports.containsKey(id)
        && !(event.getCause() == PlayerTeleportEvent.TeleportCause.PLUGIN
            && submitted(id, event.getTo()))) invalidateTeleport(id);
  }
}
