package com.iruixos.waybridge;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.flags.Flags;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

public final class WayBridge extends JavaPlugin implements Listener {
  // Chunk refreshes are deferred and processed in a bounded main-thread budget.
  // The pending keys are deduplicated so repeated chunk load notifications cannot flood the queue.
  private record ChunkKey(UUID world, int x, int z) {}

  private final java.util.LinkedHashMap<ChunkKey, Long> pendingRefreshChunks =
      new java.util.LinkedHashMap<>();

  private record NetworkKey(String name, UUID owner) {}

  private record NetworkRefresh(long cursor, String disconnectedTarget) {}

  private final java.util.LinkedHashMap<NetworkKey, NetworkRefresh> dirtyNetworks =
      new java.util.LinkedHashMap<>();
  private final java.util.LinkedHashMap<String, Store.Entry> pendingSignRefreshes =
      new java.util.LinkedHashMap<>();
  private final TravelChunks travelChunks = new TravelChunks(this);
  private final ArrivalChunkLoads arrivalChunks = new ArrivalChunkLoads();
  private org.bukkit.plugin.Plugin travelProvider;
  private SuperintendentTravel coordinator;
  private boolean warnedTravelPreparation;
  private BukkitTask refreshWorker;
  private BukkitTask diagnosticWorker;
  private Logger diagnosticLogger;
  private FileHandler diagnosticFileHandler;
  private long chunkLookupNanos, signRefreshNanos, physicsLookupNanos;
  private long chunkLookups, signRefreshes, physicsLookups, skippedSignUpdates;
  private long lastQueueWarning;
  private Store store;
  private Migration migration;
  private Repair repair;
  private SignReconciliationService reconciliation;
  private final Map<UUID, PendingTeleport> pendingTeleports = new HashMap<>();
  // A player has at most one countdown/chunk-load/teleport operation in flight.
  // Generation tokens invalidate callbacks after disconnect, death or replacement.
  private final Map<UUID, UUID> activeTeleports = new HashMap<>();
  private final Map<UUID, Location> teleportOrigins = new HashMap<>();

  private record Submission(UUID token, Store.Trip route, Location arrival) {}

  // Only populated during the synchronous call to Player.teleport. Nested events can
  // invalidate a trip, so the original intent must survive until that call returns.
  private final Map<UUID, Submission> submissions = new HashMap<>();
  private final Set<String> signUpdateWarnings = new java.util.HashSet<>();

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

  private record PrivacySelection(boolean makePrivate, long expiresAt) {}

  private final Map<UUID, PrivacySelection> privacySelections = new HashMap<>();
  private final Map<UUID, Long> relinkSelections = new HashMap<>();
  private final Map<UUID, Long> cooldown = new HashMap<>();

  private record PendingReservation(
      String name, UUID owner, int links, UUID token, long expiresAt) {}

  private final Map<String, PendingReservation> pendingReservations = new HashMap<>();

  private static String reservationActor(org.bukkit.command.CommandSender sender) {
    return sender instanceof Player p ? p.getUniqueId().toString() : "console:" + sender.getName();
  }

  private void reservationMessage(org.bukkit.command.CommandSender sender, String message) {
    sender.sendMessage(
        Component.text("[WayBridge]: ", NamedTextColor.AQUA)
            .append(Component.text(message, NamedTextColor.WHITE)));
  }

  private void reservationCommand(org.bukkit.command.CommandSender sender, String[] args) {
    if (!sender.hasPermission("waybridge.admin")) {
      sender.sendMessage("§cAdministrator permission required.");
      return;
    }
    if (args.length < 2) {
      reservationMessage(
          sender, "Usage: /waybridge reservation info <name> | clear <name> | confirm <token>");
      return;
    }
    String action = args[1].toLowerCase(Locale.ROOT);
    try {
      if (action.equals("confirm")) {
        String actor = reservationActor(sender);
        PendingReservation pending = pendingReservations.remove(actor);
        if (pending == null
            || args.length != 3
            || !pending.token().toString().equals(args[2])
            || System.currentTimeMillis() > pending.expiresAt()) {
          reservationMessage(
              sender,
              "Confirmation missing, expired, or invalid. Run /waybridge reservation clear <name> again.");
          return;
        }
        if (store.target(pending.name()) != null) {
          reservationMessage(sender, "An active WarpTarget now uses this name; clearing refused.");
          return;
        }
        if (!store.clearReservation(pending.name(), pending.owner(), pending.links())) {
          reservationMessage(
              sender, "Reservation changed since preview; no changes made. Inspect it again.");
          return;
        }
        getLogger()
            .warning(
                "Admin "
                    + sender.getName()
                    + " cleared reservation for '"
                    + pending.name()
                    + "' previously owned by "
                    + pending.owner()
                    + " ("
                    + pending.links()
                    + " orphaned signs retained).");
        reservationMessage(
            sender,
            "Cleared name reservation for '"
                + pending.name()
                + "'. Existing orphaned Warp signs were not modified or relinked.");
        return;
      }
      if (!(action.equals("info") || action.equals("clear")) || args.length < 3) {
        reservationMessage(
            sender, "Usage: /waybridge reservation info <name> | clear <name> | confirm <token>");
        return;
      }
      String name = String.join(" ", java.util.Arrays.copyOfRange(args, 2, args.length)).trim();
      if (!NAME.matcher(name).matches()) {
        reservationMessage(sender, "Invalid name (1–16 letters, digits, spaces, _ or -).");
        return;
      }
      Store.Reservation claim = store.reservation(name);
      Store.Entry active = store.target(name);
      if (claim == null) {
        reservationMessage(
            sender,
            "No reservation found for '"
                + name
                + "'."
                + (active == null ? "" : " An active WarpTarget exists."));
        return;
      }
      String ownerName =
          Objects.requireNonNullElse(
              Bukkit.getOfflinePlayer(claim.owner()).getName(), claim.owner().toString());
      reservationMessage(
          sender,
          "Reservation '"
              + claim.name()
              + "': owner "
              + ownerName
              + " ("
              + claim.owner()
              + "), "
              + claim.linkedSigns()
              + " associated Warp sign(s), active target: "
              + (active == null ? "no" : "yes")
              + ".");
      if (action.equals("info")) return;
      if (active != null) {
        reservationMessage(
            sender,
            "Cannot clear an active WarpTarget's reservation. Remove the target normally first.");
        return;
      }
      UUID token = UUID.randomUUID();
      pendingReservations.put(
          reservationActor(sender),
          new PendingReservation(
              claim.name(),
              claim.owner(),
              claim.linkedSigns(),
              token,
              System.currentTimeMillis() + 30000));
      sender.sendMessage(
          Component.text("[WayBridge]: ", NamedTextColor.AQUA)
              .append(
                  Component.text(
                      "WARNING: Clearing permits another player to claim this name; "
                          + claim.linkedSigns()
                          + " orphaned sign(s) remain unchanged. ",
                      NamedTextColor.GOLD))
              .append(
                  Component.text("[Confirm Clear]", NamedTextColor.RED)
                      .clickEvent(ClickEvent.runCommand("/waybridge reservation confirm " + token))
                      .hoverEvent(
                          HoverEvent.showText(Component.text("Confirm within 30 seconds")))));
      reservationMessage(
          sender, "Confirmation expires in 30 seconds. Nothing has been changed yet.");
    } catch (SQLException ex) {
      error(ex);
      reservationMessage(sender, "Unable to inspect or update the reservation; check server logs.");
    }
  }

  static boolean validName(String name, int max) {
    return name.length() <= max && NAME.matcher(name).matches();
  }

  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_ -]{1,16}");
  private org.bukkit.configuration.file.YamlConfiguration settings =
      new org.bukkit.configuration.file.YamlConfiguration();
  private TravelEffects effects;

  @Override
  public org.bukkit.configuration.file.FileConfiguration getConfig() {
    return settings;
  }

  @Override
  public void reloadConfig() {
    loadSettings();
  }

  private boolean loadSettings() {
    try (var defaults = getTextResource("config.yml")) {
      var next = WayBridgeConfig.load(new java.io.File(getDataFolder(), "config.yml"), defaults);
      var nextEffects = new TravelEffects(next, getLogger()::warning);
      settings = next;
      effects = nextEffects;
      return true;
    } catch (IOException
        | org.bukkit.configuration.InvalidConfigurationException
        | RuntimeException ex) {
      getLogger().severe("Configuration rejected: " + ex.getMessage());
      return false;
    }
  }

  @Override
  public void onEnable() {
    saveDefaultConfig();
    if (!loadSettings()) {
      getServer().getPluginManager().disablePlugin(this);
      return;
    }
    try {
      store = new Store(getDataFolder());
    } catch (Exception e) {
      getLogger().severe("SQLite unavailable: " + e);
      getServer().getPluginManager().disablePlugin(this);
      return;
    }
    initializeDiagnosticLogging();
    getServer().getPluginManager().registerEvents(this, this);
    refreshWorker = Bukkit.getScheduler().runTaskTimer(this, this::processRefreshQueue, 1L, 1L);
    diagnosticWorker = Bukkit.getScheduler().runTaskTimer(this, this::logPerformance, 1200L, 1200L);
    migration = new Migration(this, store);
    reconciliation = new SignReconciliationService(this, store);
    repair = new Repair(this, store, reconciliation);
    migration.resumeJournals();
    for (World world : Bukkit.getWorlds()) {
      for (var chunk : world.getLoadedChunks())
        queueChunk(world.getUID(), chunk.getX(), chunk.getZ());
    }
    Objects.requireNonNull(getCommand("waybridge"))
        .setExecutor(
            (sender, cmd, label, args) -> {
              if (args.length == 0 || args[0].equalsIgnoreCase("help")) {
                int page = 1;
                if (args.length > 1)
                  try {
                    page = Integer.parseInt(args[1]);
                  } catch (NumberFormatException ignored) {
                  }
                sendHelp(sender, page);
                return true;
              }
              if (args[0].equalsIgnoreCase("relink")) {
                if (!(sender instanceof Player p)) {
                  sender.sendMessage("§cA player must select the sign.");
                  return true;
                }
                privacySelections.remove(p.getUniqueId());
                relinkSelections.put(p.getUniqueId(), System.currentTimeMillis() + 30000);
                p.sendMessage(
                    Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                        .append(
                            Component.text(
                                "Left-click an orphaned Warp sign within 30 seconds to relink it to the current WarpTarget.",
                                NamedTextColor.WHITE)));
                return true;
              }
              if (args[0].equalsIgnoreCase("private") || args[0].equalsIgnoreCase("public")) {
                if (!(sender instanceof Player p)) {
                  sender.sendMessage("§cA player must select the sign.");
                  return true;
                }
                relinkSelections.remove(p.getUniqueId());
                privacySelections.put(
                    p.getUniqueId(),
                    new PrivacySelection(
                        args[0].equalsIgnoreCase("private"), System.currentTimeMillis() + 30000));
                p.sendMessage(
                    Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                        .append(
                            Component.text(
                                "Left-click a WarpTarget within 30 seconds to make it "
                                    + (args[0].equalsIgnoreCase("private") ? "private" : "public")
                                    + ".",
                                NamedTextColor.WHITE)));
                return true;
              }
              if (args[0].equalsIgnoreCase("invite")
                  || args[0].equalsIgnoreCase("uninvite")
                  || args[0].equalsIgnoreCase("invites")) {
                if (!(sender instanceof Player p)) {
                  sender.sendMessage("§cPlayer command only.");
                  return true;
                }
                boolean listing = args[0].equalsIgnoreCase("invites");
                if (args.length < (listing ? 2 : 3)) {
                  p.sendMessage(
                      "§cUsage: /waybridge "
                          + args[0]
                          + " <target>"
                          + (listing ? "" : " <player>"));
                  return true;
                }
                try {
                  String targetName = InviteArguments.target(args, listing);
                  Store.Entry target = store.target(targetName);
                  if (target == null) {
                    p.sendMessage("§cWarpTarget not found.");
                    return true;
                  }
                  if (!target.owner().equals(p.getUniqueId()) && !admin(p)) {
                    p.sendMessage("§cOnly the target owner may manage invitations.");
                    return true;
                  }
                  if (!listing && migration.holdsRender(target.position())) {
                    p.sendMessage("§cTarget awaiting migration recovery.");
                    return true;
                  }
                  if (listing) {
                    List<UUID> invited = store.invites(target);
                    p.sendMessage(
                        "§b[WayBridge]: §fInvitations for §5\""
                            + target.name()
                            + "\"§f: "
                            + invited.size());
                    for (UUID id : invited)
                      p.sendMessage(
                          "§7• §f"
                              + Objects.requireNonNullElse(
                                  Bukkit.getOfflinePlayer(id).getName(), id.toString()));
                  } else {
                    org.bukkit.OfflinePlayer player =
                        Bukkit.getOfflinePlayerIfCached(args[args.length - 1]);
                    if (player == null) {
                      p.sendMessage(
                          "§cPlayer not found in the server's profile cache. They must join first.");
                      return true;
                    }
                    if (player.getUniqueId().equals(target.owner())) {
                      p.sendMessage("§cThe target owner already has access.");
                      return true;
                    }
                    store.invite(target, player.getUniqueId(), args[0].equalsIgnoreCase("invite"));
                    p.sendMessage(
                        Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                            .append(
                                Component.text(
                                    (args[0].equalsIgnoreCase("invite") ? "Invited " : "Removed ")
                                        + args[args.length - 1]
                                        + (args[0].equalsIgnoreCase("invite") ? " to " : " from "),
                                    NamedTextColor.WHITE))
                            .append(
                                Component.text(
                                    "\"" + target.name() + "\"", NamedTextColor.DARK_PURPLE)));
                  }
                } catch (SQLException ex) {
                  error(ex);
                  p.sendMessage("§cCould not update invitations.");
                }
                return true;
              }
              if (args[0].equalsIgnoreCase("repair")) {
                if (!sender.hasPermission("waybridge.admin")) {
                  sender.sendMessage("§cAdministrator permission required.");
                  return true;
                }
                repair.command(sender, java.util.Arrays.copyOfRange(args, 1, args.length));
                return true;
              }
              if (args[0].equalsIgnoreCase("reservation")) {
                reservationCommand(sender, args);
                return true;
              }
              if (args[0].equalsIgnoreCase("migrate")) {
                if (!sender.hasPermission("waybridge.admin")) {
                  sender.sendMessage("§cAdministrator permission required.");
                  return true;
                }
                migration.command(sender, java.util.Arrays.copyOfRange(args, 1, args.length));
                return true;
              }
              if (args[0].equalsIgnoreCase("reload")) {
                if (!sender.hasPermission("waybridge.admin")) {
                  sender.sendMessage("§cYou do not have permission to reload WayBridge.");
                  return true;
                }
                if (loadSettings()) sender.sendMessage("§aWayBridge configuration reloaded.");
                else
                  sender.sendMessage(
                      "§cInvalid config.yml. Previous settings are still active. See the console.");
                return true;
              }
              if (args[0].equalsIgnoreCase("list")) {
                var targets = store.targets();
                sender.sendMessage(
                    Component.text("[WayBridge] ", NamedTextColor.AQUA)
                        .append(
                            Component.text(
                                "Registered WarpTargets (" + targets.size() + "):",
                                NamedTextColor.WHITE)));
                if (targets.isEmpty()) sender.sendMessage("§7No WarpTargets are registered.");
                for (Store.Entry e : targets)
                  sender.sendMessage(
                      "§7• §5" + e.name() + " §7(" + e.x() + ", " + e.y() + ", " + e.z() + ")");
                return true;
              }
              if (args[0].equalsIgnoreCase("inspect")) {
                if (!(sender instanceof Player p)) {
                  sender.sendMessage("§cThis command requires a player.");
                  return true;
                }
                Block b = p.getTargetBlockExact(6);
                if (b == null) {
                  p.sendMessage("§cLook at a registered sign within 6 blocks.");
                  return true;
                }
                try {
                  Store.Entry e = store.at(b.getLocation());
                  if (e == null) {
                    p.sendMessage("§cNot a registered WayBridge sign.");
                    return true;
                  }
                  p.sendMessage(
                      Component.text("[WayBridge] ", NamedTextColor.AQUA)
                          .append(
                              Component.text(
                                  (e.kind().equals("TARGET") ? "WarpTarget" : "Warp") + " ",
                                  NamedTextColor.WHITE))
                          .append(
                              Component.text("\"" + e.name() + "\"", NamedTextColor.DARK_PURPLE)));
                  p.sendMessage(
                      "§7Physical source: §f"
                          + reconciliation.classify(e).name().toLowerCase(Locale.ROOT)
                          + " §7| Registration: §fpresent");
                  Store.Entry target = e.kind().equals("TARGET") ? e : store.cachedTarget(e.name());
                  boolean linked =
                      target != null && (e.kind().equals("TARGET") || store.validLink(e, target));
                  p.sendMessage(
                      "§7Link identity: §f" + (linked ? "current" : "missing or changed"));
                  if (!linked) return true;
                  boolean allowed =
                      p.hasPermission("waybridge.use")
                          && (admin(p) || store.allowed(target, p.getUniqueId()));
                  p.sendMessage("§7Travel access: §f" + (allowed ? "allowed" : "denied"));
                  if (!allowed) return true;
                  p.sendMessage("§7Owner UUID: §f" + e.owner());
                  p.sendMessage("§7Sign coordinates: §f" + e.x() + ", " + e.y() + ", " + e.z());
                  if (e.kind().equals("TARGET"))
                    p.sendMessage("§7Linked Warp signs: §f" + store.linkedCount(e));
                  var status = reconciliation.classify(target);
                  p.sendMessage(
                      "§7Physical destination: §f" + status.name().toLowerCase(Locale.ROOT));
                  if (status == SignReconciliationService.Condition.VALID) {
                    Location landing = safeArrival(target.location());
                    p.sendMessage(
                        "§7Landing in loaded chunks: §f"
                            + (landing == null ? "none found" : "available"));
                  } else p.sendMessage("§7Landing: §fnot checked");
                } catch (SQLException ex) {
                  error(ex);
                  p.sendMessage("§cUnable to inspect this sign.");
                }
                return true;
              }
              sender.sendMessage("§cUnknown WayBridge command. Use /waybridge help.");
              return true;
            });
    Objects.requireNonNull(getCommand("waybridge"))
        .setTabCompleter(new WayBridgeTabCompleter(store));
    logStartupBanner();
  }

  private void helpLine(
      org.bukkit.command.CommandSender sender, String command, String description) {
    sender.sendMessage(
        Component.text("  " + command, NamedTextColor.AQUA)
            .append(Component.text("  — " + description, NamedTextColor.GRAY)));
  }

  private void sendHelp(org.bukkit.command.CommandSender sender, int requestedPage) {
    int page = Math.max(1, Math.min(2, requestedPage));
    sender.sendMessage(
        Component.text("──────── WayBridge Help (" + page + "/2) ────────", NamedTextColor.AQUA));
    if (page == 1) {
      sender.sendMessage(Component.text("Create and use warp signs", NamedTextColor.WHITE));
      helpLine(
          sender,
          "[WarpTarget] / [WPT]",
          "Line 1: create a destination (short form for hanging signs)");
      helpLine(
          sender,
          "[Warp] / [WP]",
          "Line 1: create a connecting sign (short form for hanging signs)");
      sender.sendMessage(
          Component.text(
              "  Line 2: warp name (1–16 letters, digits, spaces, _ or -)", NamedTextColor.GRAY));
      sender.sendMessage(
          Component.text(
              "  WarpTarget line 3: Private (optional, case-insensitive)", NamedTextColor.GRAY));
      sender.sendMessage(
          Component.text("  Other lines are filled automatically", NamedTextColor.GRAY));
      sender.sendMessage(
          Component.text("  Right-click a linked [Warp] sign to teleport", NamedTextColor.GRAY));
      sender.sendMessage(
          Component.text(
              "  Names are globally unique; create the target first", NamedTextColor.GRAY));
    } else {
      sender.sendMessage(Component.text("Commands and protection", NamedTextColor.WHITE));
      helpLine(sender, "/waybridge help [page]", "Show these help pages");
      helpLine(sender, "/waybridge list", "List registered destinations");
      helpLine(sender, "/waybridge inspect", "Inspect the sign you're looking at");
      helpLine(sender, "/waybridge private | public", "Then left-click your WarpTarget");
      helpLine(sender, "/waybridge relink", "Left-click an orphaned Warp sign to reconnect");
      helpLine(sender, "/waybridge invite <target> <player>", "Grant private access");
      helpLine(sender, "/waybridge uninvite <target> <player>", "Revoke private access");
      helpLine(sender, "/waybridge invites <target>", "List invited players");
      if (sender.hasPermission("waybridge.admin"))
        helpLine(
            sender,
            "/waybridge repair scan | list | cleanup",
            "Review and safely remove missing sign registrations (admin)");
      if (sender.hasPermission("waybridge.admin"))
        helpLine(
            sender, "/waybridge reservation info <name>", "Inspect a name reservation (admin)");
      if (sender.hasPermission("waybridge.admin"))
        helpLine(
            sender,
            "/waybridge reservation clear <name>",
            "Safely clear a name reservation with confirmation (admin)");
      if (sender.hasPermission("waybridge.admin"))
        helpLine(sender, "/waybridge reload", "Reload configuration (admin)");
      if (sender.hasPermission("waybridge.admin"))
        helpLine(sender, "/waybridge migrate", "SignWarpX migration and rollback wizards (admin)");
      sender.sendMessage(
          Component.text(
              "  Registered signs cannot be edited; break and recreate them", NamedTextColor.GRAY));
      sender.sendMessage(
          Component.text(
              "  Only owners and admins may break registered signs", NamedTextColor.GRAY));
    }
    Component navigation = Component.text("Page " + page + " of 2  ", NamedTextColor.GRAY);
    if (page > 1)
      navigation =
          navigation.append(
              Component.text("◀ Previous", NamedTextColor.AQUA)
                  .clickEvent(ClickEvent.runCommand("/waybridge help " + (page - 1)))
                  .hoverEvent(HoverEvent.showText(Component.text("Go to page " + (page - 1)))));
    if (page < 2)
      navigation =
          navigation.append(
              Component.text("  Next ▶", NamedTextColor.AQUA)
                  .clickEvent(ClickEvent.runCommand("/waybridge help " + (page + 1)))
                  .hoverEvent(HoverEvent.showText(Component.text("Go to page " + (page + 1)))));
    sender.sendMessage(navigation);
  }

  private void logStartupBanner() {
    String version = getPluginMeta().getVersion();
    String minecraft = getServer().getMinecraftVersion();
    String paper = Bukkit.getServer().getBukkitVersion().split("-")[0];
    // Paper builds may report versions such as 26.3.build.244.
    paper = paper.replaceFirst("\\.build\\..*$", "");
    String[] lines = {
      "[W] WayBridge v" + version, "by iruixos", "Paper " + paper + " / MC " + minecraft
    };
    int interior = Math.max(40, Arrays.stream(lines).mapToInt(String::length).max().orElse(0) + 2);
    String border = "+" + "-".repeat(interior) + "+";
    getLogger().info("");
    getLogger().info(border);
    for (String line : lines) {
      int spaces = interior - line.length();
      int left = spaces / 2;
      int right = spaces - left;
      getLogger().info("|" + " ".repeat(left) + line + " ".repeat(right) + "|");
    }
    getLogger().info(border);
    getLogger().info("");
    int targets = store.targets().size();
    int warps = store.signCount() - targets;
    getLogger()
        .info(
            "Loaded "
                + targets
                + " warp target"
                + (targets == 1 ? "" : "s")
                + ", "
                + warps
                + " warp sign"
                + (warps == 1 ? "" : "s"));
  }

  @Override
  public void onDisable() {
    if (repair != null) repair.clear();
    if (refreshWorker != null) refreshWorker.cancel();
    if (diagnosticWorker != null) diagnosticWorker.cancel();
    pendingRefreshChunks.clear();
    dirtyNetworks.clear();
    pendingSignRefreshes.clear();
    signUpdateWarnings.clear();
    if (reconciliation != null) reconciliation.clear();
    activeTeleports.clear();
    teleportOrigins.clear();
    submissions.clear();
    for (UUID id : new ArrayList<>(pendingTeleports.keySet())) cancelCountdown(id, null);
    privacySelections.clear();
    relinkSelections.clear();
    pendingReservations.clear();
    cooldown.clear();
    travelProvider = null;
    coordinator = null;
    if (migration != null) migration.stop();
    if (store != null) {
      try {
        store.close();
      } catch (SQLException ex) {
        getLogger().warning(ex.toString());
      }
      store = null;
    }
    closeDiagnosticLogging();
  }

  private void error(Exception ex) {
    getLogger().severe("Database error: " + ex);
  }

  private boolean admin(Player p) {
    return p.isOp() || p.hasPermission("waybridge.admin");
  }

  private boolean region(Player p, Location l) {
    if (!getConfig().getBoolean("respect-worldguard", true)) return true;
    var protection = getServer().getPluginManager().getPlugin("WorldGuard");
    if (protection == null) return true;
    if (!protection.isEnabled()) return false;
    try {
      var query = WorldGuard.getInstance().getPlatform().getRegionContainer().createQuery();
      var local = WorldGuardPlugin.inst().wrapPlayer(p);
      return query.testState(BukkitAdapter.adapt(l), local, Flags.BUILD);
    } catch (RuntimeException | LinkageError e) {
      getLogger().warning("WorldGuard check failed: " + e);
      return false;
    }
  }

  /**
   * Public integration API for other plugins, including VanillaPlusSuite. Returns true for any
   * registered WayBridge sign, whether its destination is currently active or missing. Committed
   * registrations are indexed in memory.
   *
   * <p>Call on the primary server thread. When state is unavailable, fail closed so integrations do
   * not accidentally modify protected signs.
   *
   * @param block the block to check; null is treated as unregistered
   * @return whether WayBridge has a registration at this block position
   */
  public boolean isRegisteredSign(Block block) {
    if (block == null) return false;
    if (!Bukkit.isPrimaryThread() || store == null) return true;
    return at(block) != null;
  }

  /** Exact registered sign or physical supporting block; primary thread only. */
  public boolean isRegisteredSignOrSupport(Block block) {
    if (block == null) return false;
    if (!Bukkit.isPrimaryThread() || store == null) return true;
    return at(block) != null || supportsRegisteredSign(block);
  }

  /** Area placement query retaining the one-block safety margin around each sign. */
  public boolean hasRegisteredSigns(World world, org.bukkit.util.BoundingBox box) {
    return hasProtectedBlocks(world, box);
  }

  /** Indexed placement API for Mark & Mantle. The query never opens a chunk or reads SQL. */
  public boolean hasProtectedBlocks(World world, org.bukkit.util.BoundingBox box) {
    if (!Bukkit.isPrimaryThread() || world == null || box == null || store == null) return true;
    return store.overlaps(world.getUID(), box);
  }

  private org.bukkit.plugin.Plugin mamProvider;
  private java.lang.reflect.Method mamMethod;

  boolean mamProtected(Block block) {
    return mamProtected(block.getWorld(), block.getX(), block.getY(), block.getZ());
  }

  boolean mamProtected(World world, int x, int y, int z) {
    var mam = Bukkit.getPluginManager().getPlugin("MarkAndMantle");
    if (mam != mamProvider) {
      mamProvider = mam;
      mamMethod = null;
      if (mam != null)
        try {
          mamMethod =
              mam.getClass()
                  .getMethod("hasProtectedBlocks", World.class, org.bukkit.util.BoundingBox.class);
        } catch (ReflectiveOperationException ex) {
          getLogger().warning("Mark & Mantle protection API unavailable: " + ex.getMessage());
        }
    }
    if (mam == null) return false;
    if (!mam.isEnabled() || mamMethod == null) return true;
    try {
      return !Boolean.FALSE.equals(
          mamMethod.invoke(
              mam,
              world,
              new org.bukkit.util.BoundingBox(
                  x - 1.0, y - 1.0, z - 1.0, x + 2.0, y + 2.0, z + 2.0)));
    } catch (ReflectiveOperationException | RuntimeException ex) {
      return true;
    }
  }

  private Store.Entry at(Block b) {
    return store.cachedAt(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
  }

  private void enqueueSign(Store.Entry entry) {
    if (entry != null) pendingSignRefreshes.put(entry.position(), entry);
  }

  private long teleportCooldownMillis() {
    return java.util.concurrent.TimeUnit.SECONDS.toMillis(
        Math.max(0L, getConfig().getLong("teleport-cooldown-seconds", 3)));
  }

  private void processRefreshQueue() {
    if (Bukkit.getCurrentTick() % 1200 == 0) {
      long now = System.currentTimeMillis(), duration = teleportCooldownMillis();
      cooldown.values().removeIf(last -> now - last >= duration);
      privacySelections.values().removeIf(selection -> selection.expiresAt() < now);
      relinkSelections.values().removeIf(expiry -> expiry < now);
      pendingReservations.values().removeIf(reservation -> reservation.expiresAt() < now);
      repair.expire(now);
    }
    if (pendingRefreshChunks.isEmpty() && dirtyNetworks.isEmpty() && pendingSignRefreshes.isEmpty())
      return;
    int chunkBudget =
        Math.max(1, Math.min(8, getConfig().getInt("performance.chunk-lookups-per-tick", 1)));
    int signBudget =
        Math.max(1, Math.min(64, getConfig().getInt("performance.sign-refreshes-per-tick", 4)));
    int limit = Math.max(128, getConfig().getInt("performance.max-pending-signs", 4096));
    for (int i = 0;
        i < chunkBudget && pendingSignRefreshes.size() < limit && !pendingRefreshChunks.isEmpty();
        i++) {
      var next = pendingRefreshChunks.pollFirstEntry();
      ChunkKey key = next.getKey();
      World world = Bukkit.getWorld(key.world());
      if (world == null || !world.isChunkLoaded(key.x(), key.z())) continue;
      long start = System.nanoTime();
      int pageSize = Math.min(signBudget, limit - pendingSignRefreshes.size());
      try {
        var page = store.chunkPage(key.world(), key.x(), key.z(), next.getValue(), pageSize);
        for (var row : page) enqueueSign(row.entry());
        if (reconciliation != null)
          reconciliation.inspectLoadedChunk(page.stream().map(Store.PageRow::entry).toList());
        if (page.size() == pageSize) pendingRefreshChunks.put(key, page.getLast().cursor());
      } catch (SQLException ex) {
        error(ex);
      } finally {
        chunkLookupNanos += System.nanoTime() - start;
        chunkLookups++;
      }
    }
    if (!dirtyNetworks.isEmpty() && pendingSignRefreshes.size() < limit) {
      var next = dirtyNetworks.pollFirstEntry();
      NetworkKey key = next.getKey();
      int pageSize = Math.min(signBudget, limit - pendingSignRefreshes.size());
      try {
        NetworkRefresh job = next.getValue();
        var page = store.linkPage(key.name(), key.owner(), job.cursor(), pageSize);
        for (var row : page) {
          enqueueSign(row.entry());
          if (job.disconnectedTarget() != null && job.disconnectedTarget().equals(row.targetId()))
            effect(row.entry().location(), "unlinked");
        }
        if (page.size() == pageSize)
          dirtyNetworks.put(
              key, new NetworkRefresh(page.getLast().cursor(), job.disconnectedTarget()));
      } catch (SQLException ex) {
        error(ex);
      }
    }
    for (int i = 0; i < signBudget && !pendingSignRefreshes.isEmpty(); i++) {
      Store.Entry entry = pendingSignRefreshes.pollFirstEntry().getValue();
      long start = System.nanoTime();
      write(entry);
      signRefreshNanos += System.nanoTime() - start;
      signRefreshes++;
    }
  }

  private void initializeDiagnosticLogging() {
    if (!getConfig().getBoolean("performance.diagnostics", false)) return;
    try {
      Path logDirectory = Path.of("logs", "WayBridge");
      Files.createDirectories(logDirectory);
      // Rotate at 2 MiB, retain three files and append across server restarts.
      diagnosticFileHandler =
          new FileHandler(
              logDirectory.resolve("diagnostics-%g.log").toString(), 2 * 1024 * 1024, 3, true);
      diagnosticFileHandler.setFormatter(
          new Formatter() {
            private final DateTimeFormatter dateFormat =
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

            @Override
            public String format(LogRecord record) {
              return "["
                  + LocalDateTime.now().format(dateFormat)
                  + "] "
                  + record.getMessage()
                  + System.lineSeparator();
            }
          });
      diagnosticLogger = Logger.getLogger("WayBridge.Diagnostics." + getName());
      diagnosticLogger.setUseParentHandlers(false);
      diagnosticLogger.addHandler(diagnosticFileHandler);
      getLogger()
          .info(
              "Performance diagnostics enabled; writing to logs/WayBridge/diagnostics-0.log (rotated).");
    } catch (IOException | SecurityException exception) {
      getLogger()
          .warning("Unable to initialize WayBridge diagnostic file: " + exception.getMessage());
      closeDiagnosticLogging();
    }
  }

  private void closeDiagnosticLogging() {
    if (diagnosticFileHandler != null) {
      if (diagnosticLogger != null) diagnosticLogger.removeHandler(diagnosticFileHandler);
      diagnosticFileHandler.flush();
      diagnosticFileHandler.close();
      diagnosticFileHandler = null;
    }
    diagnosticLogger = null;
  }

  private void logPerformance() {
    if (getConfig().getBoolean("performance.diagnostics", false) && diagnosticLogger != null) {
      diagnosticLogger.info(
          String.format(
              java.util.Locale.ROOT,
              "Perf (60s): chunk queries=%d (%.2f ms total), sign refreshes=%d (%.2f ms total, %d unchanged), physics queries=%d (%.2f ms total); queued chunks=%d, signs=%d",
              chunkLookups,
              chunkLookupNanos / 1_000_000.0,
              signRefreshes,
              signRefreshNanos / 1_000_000.0,
              skippedSignUpdates,
              physicsLookups,
              physicsLookupNanos / 1_000_000.0,
              pendingRefreshChunks.size(),
              pendingSignRefreshes.size()));
    }
    chunkLookupNanos = signRefreshNanos = physicsLookupNanos = 0;
    chunkLookups = signRefreshes = physicsLookups = skippedSignUpdates = 0;
  }

  // Both full and short sign headers are first-class formats. Keep the header
  // chosen by the player so hanging signs never overflow their text area.
  static boolean targetHeader(String header) {
    return header.equalsIgnoreCase("[WarpTarget]") || header.equalsIgnoreCase("[WPT]");
  }

  static boolean warpHeader(String header) {
    return header.equalsIgnoreCase("[Warp]") || header.equalsIgnoreCase("[WP]");
  }

  static boolean matchesHeader(String header, String kind) {
    return kind.equals("TARGET") ? targetHeader(header) : warpHeader(header);
  }

  static boolean signMaterial(Material material) {
    String name = material.name();
    return name.endsWith("_SIGN") || name.endsWith("_HANGING_SIGN");
  }

  void write(Store.Entry e) {
    if (migration != null && migration.holdsRender(e.position())) return;
    Store.Entry current = store.cachedAt(e.world(), e.x(), e.y(), e.z());
    if (current == null || !current.equals(e)) return;
    e = current;
    Location loc = e.location();
    if (loc == null || !loc.isChunkLoaded()) return;
    if (mamProtected(loc.getBlock())) return;
    if (!(loc.getBlock().getState() instanceof Sign sign)) {
      warnSignUpdate(e.position(), "Registered sign block is missing; cannot refresh");
      return;
    }
    // Never rewrite an unrelated replacement sign at a stale registered location.
    String currentHeader =
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(sign.getSide(org.bukkit.block.sign.Side.FRONT).line(0))
            .trim();
    String currentName =
        net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
            .serialize(sign.getSide(org.bukkit.block.sign.Side.FRONT).line(1))
            .trim();
    if (!matchesHeader(currentHeader, e.kind()) || !currentName.equalsIgnoreCase(e.name())) {
      warnSignUpdate(
          e.position(), "Registered sign differs from world block; refusing to rewrite it");
      return;
    }
    try {
      Store.Entry target = e.kind().equals("TARGET") ? e : store.cachedTarget(e.name());
      int linkCount = e.kind().equals("TARGET") ? store.linkedCount(e) : 0;
      boolean connected =
          e.kind().equals("TARGET") ? linkCount > 0 : target != null && store.validLink(e, target);
      boolean privateTarget =
          target != null && (e.kind().equals("TARGET") || connected) && store.isPrivate(target);
      var side = sign.getSide(org.bukkit.block.sign.Side.FRONT);
      List<Component> before = List.copyOf(side.lines());
      World destinationWorld = target == null ? null : Bukkit.getWorld(target.world());
      var lines =
          MigrationJournal.renderFront(
              currentHeader,
              e.name(),
              Objects.requireNonNullElse(Bukkit.getOfflinePlayer(e.owner()).getName(), "Unknown"),
              e.kind().equals("TARGET"),
              linkCount,
              connected,
              privateTarget,
              destinationWorld == null ? "World unavailable" : destinationWorld.getName());
      for (int i = 0; i < 4; i++) side.line(i, lines.get(i));
      if (before.equals(List.of(side.line(0), side.line(1), side.line(2), side.line(3)))) {
        skippedSignUpdates++;
        signUpdateWarnings.remove(e.position());
        return;
      }
      if (!sign.update(false, false))
        warnSignUpdate(e.position(), "Sign update failed; will retry on chunk load");
      else signUpdateWarnings.remove(e.position());
    } catch (SQLException ex) {
      error(ex);
    }
  }

  private void warnSignUpdate(String position, String reason) {
    // One warning per location until a successful refresh; avoid chunk-load spam.
    if (signUpdateWarnings.add(position)) getLogger().warning(reason + " at " + position);
  }

  private void effect(Location loc, String kind) {
    effects.play(loc, kind);
  }

  private void rejectWarp(Block b, Player p, String message) {
    p.sendMessage("§c" + message);
    effect(b.getLocation(), "failure");
    // Registration occurs one tick after the sign editor closes. Return the sign item
    // and remove the invalid sign rather than leaving an apparently functional sign.
    if (!(b.getState() instanceof Sign)) return;
    // Wall-sign and hanging-sign block materials are not inventory items.
    // Capture the actual vanilla drops before removing the invalid block.
    Collection<ItemStack> drops =
        p.getGameMode() == org.bukkit.GameMode.CREATIVE ? List.of() : new ArrayList<>(b.getDrops());
    Location dropLocation = b.getLocation().add(0.5, 0.5, 0.5);
    b.setType(Material.AIR, false);
    for (ItemStack drop : drops)
      if (!drop.getType().isAir()) b.getWorld().dropItemNaturally(dropLocation, drop);
  }

  // WayBridge does not provide access to the roof of a Nether dimension. Keep this
  // rule independent of the general collision and landing-area checks: bedrock
  // roof locations can otherwise appear perfectly safe to stand on.
  static boolean netherRoof(World world, int feetY) {
    return world != null && world.getEnvironment() == World.Environment.NETHER && feetY >= 128;
  }

  private final ArrivalSearch search = new ArrivalSearch();

  private Location safeArrival(Location sign) {
    return search.find(
        sign,
        getConfig().getInt("teleport.safe-arrival.horizontal-radius", 5),
        getConfig().getInt("teleport.safe-arrival.vertical-radius", 8));
  }

  private List<ArrivalChunkLoads.Position> missingArrivalChunks(
      Location target, TravelChunks.Trip trip) {
    World world = target.getWorld();
    int radius = getConfig().getInt("teleport.safe-arrival.horizontal-radius", 5);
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
    var provider = getServer().getPluginManager().getPlugin("Superintendent");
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
          getServer().getServicesManager(),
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
        getLogger().warning("Skipping optional countdown preparation: " + failure);
      }
    }
  }

  private void registrationMessage(Player player, Store.Entry entry, boolean created) {
    String kind = entry.kind().equals("TARGET") ? "WarpTarget" : "Warp";
    player.sendMessage(
        Component.text("[WayBridge]: ", NamedTextColor.AQUA)
            .append(Component.text(kind + " ", NamedTextColor.WHITE))
            .append(Component.text("\"" + entry.name() + "\"", NamedTextColor.DARK_PURPLE))
            .append(
                Component.text(created ? " created." : " deregistered.", NamedTextColor.WHITE)));
  }

  private void refreshTargetSign(Store.Entry target) {
    enqueueSign(target);
  }

  boolean heldForMigration(Store.Entry entry) {
    return migration != null && migration.holdsRender(entry.position());
  }

  void removed(Store.Entry e) {
    pendingSignRefreshes.remove(e.position());
    signUpdateWarnings.remove(e.position());
    if (e.kind().equals("TARGET")) refresh(e.name(), e.owner());
    else enqueueSign(store.cachedTarget(e.name()));
  }

  void refresh(String name, UUID owner) {
    Store.Entry target = store.cachedTarget(name);
    if (target != null && target.owner().equals(owner)) enqueueSign(target);
    dirtyNetworks.put(
        new NetworkKey(name.toLowerCase(Locale.ROOT), owner), new NetworkRefresh(0, null));
  }

  private static final net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
      PLAIN = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();

  private static List<String> signText(List<Component> lines) {
    return lines.stream().map(line -> line == null ? "" : PLAIN.serialize(line)).toList();
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void create(SignChangeEvent event) {
    if (event.getSide() != org.bukkit.block.sign.Side.FRONT) return;
    List<String> lines = signText(event.lines());
    String header = lines.getFirst().trim();
    boolean target = targetHeader(header), warp = warpHeader(header);
    if (!target && !warp) return;
    Player p = event.getPlayer();
    Block b = event.getBlock();
    String name = lines.get(1).trim();
    int max = Math.clamp(getConfig().getInt("max-name-length", 16), 1, 16);
    if (!validName(name, max)) {
      p.sendMessage("§cInvalid name. Use up to " + max + " letters, digits, spaces, _ or -.");
      return;
    }
    String permission = target ? "waybridge.create.target" : "waybridge.create.warp";
    if (!p.hasPermission(permission) || !region(p, b.getLocation())) {
      p.sendMessage("§cYou cannot register a sign here.");
      return;
    }
    boolean requestedPrivate = target && lines.get(2).trim().equalsIgnoreCase("Private");
    String originalData = b.getBlockData().getAsString();
    // Even a rejection can remove a sign. Verify the committed edit before any
    // mutation, including refunds, and never open a chunk for a delayed event.
    Bukkit.getScheduler()
        .runTask(
            this,
            () -> {
              if (event.isCancelled()
                  || !p.isOnline()
                  || !p.hasPermission(permission)
                  || Bukkit.getWorld(b.getWorld().getUID()) != b.getWorld()
                  || !b.getWorld().isChunkLoaded(b.getX() >> 4, b.getZ() >> 4)
                  || at(b) != null
                  || !(b.getState() instanceof Sign sign)
                  || !sign.getBlockData().getAsString().equals(originalData)
                  || !signText(sign.getSide(org.bukkit.block.sign.Side.FRONT).lines()).equals(lines)
                  || !region(p, b.getLocation())) return;
              if (mamProtected(b)) {
                p.sendMessage("§cThis sign intersects protected Mark & Mantle infrastructure.");
                return;
              }
              try {
                if (target && netherRoof(b.getWorld(), b.getY())) {
                  rejectWarp(
                      b,
                      p,
                      "WarpTargets cannot be registered above the Nether ceiling (Y=128 or higher).");
                  return;
                }
                // Reject temporary or explosive supports before storing any registration.
                // Bed-use and TNT ignition can remove an attached sign without firing a
                // player sign-break event, leaving a stale database entry behind.
                String unsafeSupport = unsafeRegistrationSupport(b);
                if (unsafeSupport != null) {
                  rejectWarp(
                      b,
                      p,
                      "WayBridge signs cannot be attached to "
                          + unsafeSupport
                          + ". Place the sign on a permanent block instead.");
                  return;
                }
                Store.Entry t = store.target(name);
                UUID claim = target ? store.claim(name) : null;
                if (t != null && migration.holdsRender(t.position())) {
                  p.sendMessage("§cTarget awaiting migration recovery.");
                  return;
                }
                if (target && (t != null || (claim != null && !claim.equals(p.getUniqueId())))) {
                  p.sendMessage("§cThat warp name is already reserved.");
                  return;
                }
                if (warp && t == null) {
                  rejectWarp(b, p, "Create the WarpTarget first.");
                  return;
                }
                if (warp && !store.allowed(t, p.getUniqueId()) && !admin(p)) {
                  rejectWarp(b, p, "This WarpTarget is private.");
                  return;
                }
                Store.Entry e =
                    new Store.Entry(
                        target ? "TARGET" : "WARP",
                        name,
                        p.getUniqueId(),
                        b.getWorld().getUID(),
                        b.getX(),
                        b.getY(),
                        b.getZ(),
                        target ? null : t.owner());
                if (migration.holdsRender(e.position())) {
                  p.sendMessage("§cSign awaiting migration recovery.");
                  return;
                }
                store.add(e, requestedPrivate);
                enqueueSign(e);
                if (target) refresh(name, p.getUniqueId());
                else enqueueSign(t);
                effect(b.getLocation(), target ? "target-created" : "link-created");
                if (warp) effect(t.location(), "linked-target");
                registrationMessage(p, e, true);
                Block support = signSupport(b);
                if (support != null && loaded(support) && support.getType().hasGravity()) {
                  p.sendMessage(
                      "§e[WayBridge] Warning: This sign is attached to a gravity-affected block ("
                          + support.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ')
                          + ").");
                  p.sendMessage(
                      "§eIf the support falls and destroys the sign, WayBridge will deregister the warp automatically.");
                }
              } catch (SQLException ex) {
                error(ex);
                p.sendMessage("§cRegistration failed; check server logs.");
              }
            });
  }

  // A sign's attachment must remain intact beyond player-triggered block breaks.
  // Single-use straw beds disappear after use, and TNT can ignite/explode without
  // a sign-break event. Refuse those supports at registration for either sign kind.
  private Block signSupport(Block signBlock) {
    var data = signBlock.getBlockData();
    String type = signBlock.getType().name();
    if (data instanceof org.bukkit.block.data.type.WallHangingSign hanging) {
      for (var face : horizontalFaces(hanging.getFacing())) {
        Block support = signBlock.getRelative(face);
        if (support.getWorld().isChunkLoaded(support.getX() >> 4, support.getZ() >> 4)
            && attachedTo(signBlock, support)) return support;
      }
      return null;
    }
    if (type.contains("WALL_") && data instanceof org.bukkit.block.data.Directional directional)
      return signBlock.getRelative(directional.getFacing().getOppositeFace());
    if (type.contains("HANGING_SIGN") && !type.contains("WALL_"))
      return signBlock.getRelative(org.bukkit.block.BlockFace.UP);
    if (type.endsWith("_SIGN") && !type.contains("WALL_") && !type.contains("HANGING_"))
      return signBlock.getRelative(org.bukkit.block.BlockFace.DOWN);
    return null;
  }

  private static boolean loaded(Block block) {
    return block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4);
  }

  String unsafeRegistrationSupport(Block signBlock) {
    if (signBlock.getBlockData() instanceof org.bukkit.block.data.type.WallHangingSign hanging) {
      for (var face : horizontalFaces(hanging.getFacing())) {
        Block support = signBlock.getRelative(face);
        if (!loaded(support)) return "an unavailable support";
        if (attachedTo(signBlock, support) && support.getType() == Material.TNT) return "TNT";
      }
    }
    Block support = signSupport(signBlock);
    if (support == null || !loaded(support) || support.getType().isAir())
      return "a missing support";
    return switch (support.getType().name()) {
      case "TNT" -> "TNT";
      case "STRAW_BED" -> "straw beds";
      default -> null;
    };
  }

  // A player can break an adjacent supporting block without directly breaking a sign.
  // Protect the support regardless of sign ownership: remove the sign directly
  // first so the existing ownership checks and deregistration path always run.
  // Check direct physical attachments first. Beds are two-block structures: removing
  // either half destroys the entire bed, including signs attached to the other half.
  // The floor beneath either half can also cause the bed to pop off when removed.
  private boolean supportsRegisteredSign(Block support) {
    if (!store.maySupportSign(
        support.getWorld().getUID(), support.getX(), support.getY(), support.getZ())) return false;
    if (!loaded(support) || directlySupportsRegisteredSign(support)) return true;
    if (support.getBlockData() instanceof org.bukkit.block.data.type.Bed)
      return bedHasRegisteredSign(support);
    Block above = support.getRelative(org.bukkit.block.BlockFace.UP);
    if (above.getBlockData() instanceof org.bukkit.block.data.type.Bed)
      return bedHasRegisteredSign(above);
    return false;
  }

  private boolean directlySupportsRegisteredSign(Block support) {
    for (org.bukkit.block.BlockFace face :
        new org.bukkit.block.BlockFace[] {
          org.bukkit.block.BlockFace.UP, org.bukkit.block.BlockFace.DOWN,
          org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH,
          org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST
        }) {
      if (store.cachedAt(
              support.getWorld().getUID(),
              support.getX() + face.getModX(),
              support.getY() + face.getModY(),
              support.getZ() + face.getModZ())
          == null) continue;
      Block neighbor = support.getRelative(face);
      if (!neighbor.getWorld().isChunkLoaded(neighbor.getX() >> 4, neighbor.getZ() >> 4))
        return true;
      if (!signMaterial(neighbor.getType()) || !attachedTo(neighbor, support)) continue;
      // Fail closed on a failed SQLite lookup, like the public sign-protection API.
      return true;
    }
    return false;
  }

  private boolean bedHasRegisteredSign(Block half) {
    if (!(half.getBlockData() instanceof org.bukkit.block.data.type.Bed bed)) return false;
    if (directlySupportsRegisteredSign(half)) return true;
    org.bukkit.block.BlockFace towardOther =
        bed.getPart() == org.bukkit.block.data.type.Bed.Part.FOOT
            ? bed.getFacing()
            : bed.getFacing().getOppositeFace();
    Block other = half.getRelative(towardOther);
    if (!loaded(other)) return directlySupportsRegisteredSign(other);
    // Only associate the two halves of the same intact bed, never a neighbouring bed.
    if (!(other.getBlockData() instanceof org.bukkit.block.data.type.Bed otherBed)
        || otherBed.getPart() == bed.getPart()
        || otherBed.getFacing() != bed.getFacing()
        || other.getType() != half.getType()) return false;
    return directlySupportsRegisteredSign(other);
  }

  static List<org.bukkit.block.BlockFace> horizontalFaces(org.bukkit.block.BlockFace facing) {
    return facing.getModX() == 0
        ? List.of(org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST)
        : List.of(org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH);
  }

  static boolean attachedTo(Block signBlock, Block support) {
    var data = signBlock.getBlockData();
    String type = signBlock.getType().name();
    if (data instanceof org.bukkit.block.data.type.WallHangingSign hanging) {
      var toward = signBlock.getFace(support);
      if (toward == null || !horizontalFaces(hanging.getFacing()).contains(toward)) return false;
      var supporter = support.getBlockData();
      if (supporter instanceof org.bukkit.block.data.type.WallHangingSign next)
        return (next.getFacing().getModX() == 0) == (hanging.getFacing().getModX() == 0);
      return supporter.isFaceSturdy(toward.getOppositeFace(), org.bukkit.block.BlockSupport.FULL);
    }
    if (type.contains("WALL_") && data instanceof org.bukkit.block.data.Directional directional)
      return signBlock.getRelative(directional.getFacing().getOppositeFace()).equals(support);
    if (type.contains("HANGING_SIGN") && !type.contains("WALL_"))
      return signBlock.getRelative(org.bukkit.block.BlockFace.UP).equals(support);
    if (type.endsWith("_SIGN") && !type.contains("WALL_") && !type.contains("HANGING_"))
      return signBlock.getRelative(org.bukkit.block.BlockFace.DOWN).equals(support);
    return false;
  }

  // Event handlers delegate environmental detection and identity-safe cleanup to
  // SignReconciliationService. They never force-load chunks or cancel gravity.
  private void queueReconciliation(Block signBlock, String reason) {
    if (reconciliation != null) reconciliation.queue(signBlock, reason);
  }

  private void watchAttachedSigns(Block support, String reason) {
    if (reconciliation != null) reconciliation.watchAttachedSigns(support, reason);
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void fallingBlockChange(EntityChangeBlockEvent event) {
    if (!(event.getEntity() instanceof org.bukkit.entity.FallingBlock)) return;
    Block changed = event.getBlock();
    // Falling entities can also land and turn back into blocks. Only inspect
    // blocks that are being converted *from* a gravity-affected material.
    if (changed.getType().hasGravity() && event.getTo() != changed.getType())
      watchAttachedSigns(changed, "falling support");
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void burnSupport(BlockBurnEvent event) {
    watchAttachedSigns(event.getBlock(), "burning support");
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void fadeSupport(BlockFadeEvent event) {
    watchAttachedSigns(event.getBlock(), "support fade");
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void fluidChange(BlockFromToEvent event) {
    Block to = event.getToBlock();
    if (at(to) != null
        && to.getWorld().isChunkLoaded(to.getX() >> 4, to.getZ() >> 4)
        && signMaterial(to.getType())) queueReconciliation(to, "fluid displacement");
  }

  @EventHandler(priority = EventPriority.LOWEST)
  public void protectBreak(BlockBreakEvent event) {
    if (supportsRegisteredSign(event.getBlock())) {
      event.setCancelled(true);
      event
          .getPlayer()
          .sendMessage(
              "§cThis block supports a registered WayBridge sign. Remove the sign directly first.");
      return;
    }
    Store.Entry e = at(event.getBlock());
    if (e == null) return;
    Player p = event.getPlayer();
    if (migration.holdsRender(e.position())) {
      event.setCancelled(true);
      p.sendMessage("§cSign awaiting migration recovery.");
      return;
    }
    if ((!e.owner().equals(p.getUniqueId())
            && !admin(p)
            && !(e.kind().equals("WARP") && isTargetOwner(e, p)))
        || !region(p, event.getBlock().getLocation())) {
      event.setCancelled(true);
      p.sendMessage("§cThis WayBridge sign is protected.");
    }
  }

  private boolean isTargetOwner(Store.Entry warp, Player p) {
    try {
      Store.Entry target = store.target(warp.name());
      return target != null
          && store.validLink(warp, target)
          && target.owner().equals(p.getUniqueId());
    } catch (SQLException ex) {
      error(ex);
      return false;
    }
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void broke(BlockBreakEvent event) {
    Store.Entry e = at(event.getBlock());
    if (e == null) return;
    try {
      String generation = store.registrationId(e);
      Bukkit.getScheduler()
          .runTask(
              this,
              () -> {
                if (event.isCancelled()
                    || Bukkit.getWorld(e.world()) != event.getBlock().getWorld()
                    || !loaded(event.getBlock())
                    || event.getBlock().getState() instanceof Sign) return;
                try {
                  if (generation == null || !generation.equals(store.registrationId(e))) return;
                  if (heldForMigration(e)) return;
                  String disconnected = store.targetId(e);
                  store.remove(e);
                  removed(e);
                  registrationMessage(event.getPlayer(), e, false);
                  effect(event.getBlock().getLocation(), "unlinked");
                  if (e.kind().equals("TARGET")) {
                    // Keep both the visual update and the unlink feedback within the normal page
                    // budget.
                    dirtyNetworks.put(
                        new NetworkKey(e.name().toLowerCase(Locale.ROOT), e.owner()),
                        new NetworkRefresh(0, disconnected));
                  } else {
                    Store.Entry target = store.target(e.name());
                    if (target != null
                        && target.owner().equals(e.targetOwner())
                        && disconnected != null
                        && disconnected.equals(store.targetId(target)))
                      effect(target.location(), "unlinked");
                  }
                } catch (SQLException ex) {
                  error(ex);
                }
              });
    } catch (SQLException ex) {
      error(ex);
    }
  }

  // Other plugins can open either sign face without a normal click. Block the
  // editor and independently reject submissions made through an existing editor.
  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void openEditor(io.papermc.paper.event.player.PlayerOpenSignEvent event) {
    Sign sign = event.getSign();
    if (sign.isPlaced() && at(sign.getBlock()) != null) event.setCancelled(true);
  }

  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void change(SignChangeEvent event) {
    if (at(event.getBlock()) != null) event.setCancelled(true);
  }

  // A matching name is only a hint: never grant access or reconnect on name alone.
  private void missingWarpMessage(Player player, Store.Entry warp) throws SQLException {
    Store.Entry replacement = store.target(warp.name());
    if (replacement != null
        && !store.validLink(warp, replacement)
        && replacement.owner().equals(warp.targetOwner())
        && (warp.owner().equals(player.getUniqueId())
            || replacement.owner().equals(player.getUniqueId())
            || admin(player))
        && (store.allowed(replacement, player.getUniqueId()) || admin(player))
        && region(player, warp.location())) {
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

  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void interact(PlayerInteractEvent event) {
    if (event.getClickedBlock() == null
        || event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return;
    Block clicked = event.getClickedBlock();
    if (event.getAction() == Action.LEFT_CLICK_BLOCK) {
      Player p = event.getPlayer();
      Long relinkUntil = relinkSelections.get(p.getUniqueId());
      if (relinkUntil != null) {
        event.setCancelled(true);
        if (System.currentTimeMillis() > relinkUntil) {
          relinkSelections.remove(p.getUniqueId());
          p.sendMessage("§cWarp relink selection expired.");
          return;
        }
        Store.Entry warp = at(clicked);
        if (warp == null || !warp.kind().equals("WARP")) {
          p.sendMessage("§eSelect a registered orphaned Warp sign.");
          return;
        }
        try {
          Store.Entry target = store.target(warp.name());
          if (target == null) {
            p.sendMessage("§cNo WarpTarget with this name exists.");
            return;
          }
          if (migration.holdsRender(warp.position()) || migration.holdsRender(target.position())) {
            p.sendMessage("§cSign awaiting migration recovery.");
            return;
          }
          if (store.validLink(warp, target)) {
            relinkSelections.remove(p.getUniqueId());
            p.sendMessage("§eThis Warp sign is already linked.");
            return;
          }
          if (!target.owner().equals(warp.targetOwner())) {
            p.sendMessage("§cThe new WarpTarget has a different owner; relinking is prohibited.");
            return;
          }
          if (!warp.owner().equals(p.getUniqueId())
              && !target.owner().equals(p.getUniqueId())
              && !admin(p)) {
            p.sendMessage(
                "§cOnly the Warp sign owner, WarpTarget owner, or an administrator can relink this sign.");
            return;
          }
          if (!store.allowed(target, p.getUniqueId()) && !admin(p)) {
            p.sendMessage("§cYou do not have access to this private WarpTarget.");
            return;
          }
          if (!region(p, clicked.getLocation())) {
            p.sendMessage("§cRegion protection prevents relinking here.");
            return;
          }
          if (!(clicked.getState() instanceof Sign physical)) {
            p.sendMessage("§cThe registered Warp sign no longer exists.");
            return;
          }
          var plain =
              net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText();
          var front = physical.getSide(org.bukkit.block.sign.Side.FRONT);
          if (!warpHeader(plain.serialize(front.line(0)).trim())
              || !plain.serialize(front.line(1)).trim().equalsIgnoreCase(warp.name())) {
            p.sendMessage("§cThe sign no longer matches its registration.");
            return;
          }
          if (!store.relink(warp, target)) {
            p.sendMessage("§cUnable to relink; the sign may already be connected.");
            return;
          }
          relinkSelections.remove(p.getUniqueId());
          enqueueSign(warp);
          enqueueSign(target);
          p.sendMessage(
              Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                  .append(Component.text("Relinked Warp sign to ", NamedTextColor.WHITE))
                  .append(Component.text("\"" + target.name() + "\"", NamedTextColor.DARK_PURPLE))
                  .append(Component.text(".", NamedTextColor.WHITE)));
        } catch (SQLException ex) {
          error(ex);
          p.sendMessage("§cCould not relink this Warp sign.");
        }
        return;
      }
      PrivacySelection selection = privacySelections.get(event.getPlayer().getUniqueId());
      if (selection != null) {
        event.setCancelled(true);
        if (System.currentTimeMillis() > selection.expiresAt()) {
          privacySelections.remove(p.getUniqueId());
          p.sendMessage("§cWarpTarget selection expired.");
          return;
        }
        Store.Entry chosen = at(clicked);
        if (chosen != null
            && reconciliation.classify(chosen) != SignReconciliationService.Condition.VALID) return;
        if (chosen == null || !chosen.kind().equals("TARGET")) {
          p.sendMessage("§eSelect a registered WarpTarget sign.");
          return;
        }
        if (migration.holdsRender(chosen.position())) {
          p.sendMessage("§cSign awaiting migration recovery.");
          return;
        }
        if (!chosen.owner().equals(p.getUniqueId()) && !admin(p)) {
          p.sendMessage("§cYou do not own that WarpTarget.");
          return;
        }
        if (!region(p, clicked.getLocation())) {
          p.sendMessage("§cRegion protection prevents this change.");
          return;
        }
        try {
          store.setPrivate(chosen, selection.makePrivate());
          privacySelections.remove(p.getUniqueId());
          refresh(chosen.name(), chosen.owner());
          p.sendMessage(
              Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                  .append(Component.text("WarpTarget ", NamedTextColor.WHITE))
                  .append(Component.text("\"" + chosen.name() + "\"", NamedTextColor.DARK_PURPLE))
                  .append(
                      Component.text(
                          " is now " + (selection.makePrivate() ? "private" : "public") + ".",
                          NamedTextColor.WHITE)));
        } catch (SQLException ex) {
          error(ex);
          p.sendMessage("§cUnable to change privacy.");
        }
        return;
      }
    }
    Store.Entry e = at(clicked);
    if (e == null) {
      if (event.getAction() == Action.RIGHT_CLICK_BLOCK
          && event.getHand() == EquipmentSlot.HAND
          && signMaterial(clicked.getType())
          && clicked.getState() instanceof Sign oldSign) {
        String header =
            net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(oldSign.getSide(org.bukkit.block.sign.Side.FRONT).line(0))
                .trim();
        if (warpHeader(header) || targetHeader(header)) {
          event.setCancelled(true);
          String warpName =
              net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                  .serialize(oldSign.getSide(org.bukkit.block.sign.Side.FRONT).line(1))
                  .trim();
          String signType = (targetHeader(header)) ? "WarpTarget" : "Warp";
          if (migration != null && migration.isLegacySign(oldSign)) {
            event
                .getPlayer()
                .sendMessage(
                    Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                        .append(
                            Component.text(
                                "Legacy SignWarpX sign detected for ", NamedTextColor.WHITE))
                        .append(Component.text("\"" + warpName + "\"", NamedTextColor.DARK_PURPLE))
                        .append(
                            Component.text(". Ask an administrator to run ", NamedTextColor.WHITE))
                        .append(Component.text("/waybridge migrate", NamedTextColor.DARK_PURPLE))
                        .append(Component.text(" to convert it.", NamedTextColor.WHITE)));
            return;
          }
          event
              .getPlayer()
              .sendMessage(
                  Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                      .append(Component.text(signType + " ", NamedTextColor.WHITE))
                      .append(Component.text("\"" + warpName + "\"", NamedTextColor.DARK_PURPLE))
                      .append(
                          Component.text(
                              " is not registered. Break and recreate this sign to register it.",
                              NamedTextColor.WHITE)));
        }
      }
      return;
    }
    if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
    if (!signMaterial(clicked.getType())) return;
    // Cancels editor opening, dye/glow/wax changes, and other right-click edits.
    // Applies to either hand; teleportation itself is main-hand only.
    event.setCancelled(true);
    if (event.getHand() != EquipmentSlot.HAND
        || reconciliation.classify(e) != SignReconciliationService.Condition.VALID) return;
    if (migration.holdsRender(e.position())) {
      event.getPlayer().sendMessage("§eThis sign is waiting for migration or rollback to finish.");
      return;
    }
    if (e.kind().equals("TARGET")) {
      refreshTargetSign(e);
      showWarpTargetOptions(event.getPlayer(), e);
      return;
    }
    if (!e.kind().equals("WARP")) return;
    Player p = event.getPlayer();
    if (!p.hasPermission("waybridge.use")) {
      p.sendMessage("§cNo permission to use WayBridge.");
      return;
    }
    Long last = cooldown.get(p.getUniqueId());
    if (last != null && System.currentTimeMillis() - last < teleportCooldownMillis()) return;
    try {
      if (activeTeleports.containsKey(p.getUniqueId())
          || pendingTeleports.containsKey(p.getUniqueId())
          || submissions.containsKey(p.getUniqueId())) {
        p.sendMessage("§eYou already have a teleport pending.");
        return;
      }
      Store.Entry t = store.cachedTarget(e.name());
      Store.Trip route = store.captureTrip(e, t);
      if (route == null) {
        missingWarpMessage(p, e);
        enqueueSign(e);
        return;
      }
      if (!admin(p) && !store.allowed(t, p.getUniqueId())) {
        p.sendMessage("§cYou do not have permission to use this private WarpTarget.");
        return;
      }
      if (getConfig().getBoolean("teleport.countdown.enabled", true)
          && getConfig().getInt("teleport.countdown.seconds", 5) > 0) {
        beginCountdown(p, route);
      } else {
        performTeleport(p, route);
      }
    } catch (SQLException ex) {
      error(ex);
      p.sendMessage("§cWarp lookup failed.");
    }
  }

  private void showWarpTargetOptions(Player player, Store.Entry target) {
    Component prefix = Component.text("[WayBridge]: ", NamedTextColor.AQUA);
    Component warpName = Component.text("\"" + target.name() + "\"", NamedTextColor.DARK_PURPLE);
    // Right-click never opens the vanilla editor on registered WayBridge signs.
    if (!target.owner().equals(player.getUniqueId()) && !admin(player)) {
      player.sendMessage(
          prefix
              .append(Component.text("WarpTarget ", NamedTextColor.WHITE))
              .append(warpName)
              .append(
                  Component.text(
                      " is protected; only its owner or an administrator can manage it.",
                      NamedTextColor.WHITE)));
      return;
    }
    try {
      boolean privateTarget = store.isPrivate(target);
      String command = privateTarget ? "/waybridge public" : "/waybridge private";
      String label = privateTarget ? "Make Public" : "Make Private";
      player.sendMessage(
          prefix
              .append(Component.text("WarpTarget ", NamedTextColor.WHITE))
              .append(warpName)
              .append(
                  Component.text(
                      " is currently "
                          + (privateTarget ? "private" : "public")
                          + ". Registered signs cannot be edited directly.",
                      NamedTextColor.WHITE)));
      player.sendMessage(
          Component.text("  ", NamedTextColor.GRAY)
              .append(
                  Component.text("[" + label + "]", NamedTextColor.AQUA)
                      .clickEvent(ClickEvent.runCommand(command))
                      .hoverEvent(
                          HoverEvent.showText(
                              Component.text(
                                  "Run " + command + ", then left-click this WarpTarget"))))
              .append(
                  Component.text(
                      "  Click, then left-click the WarpTarget to change privacy.",
                      NamedTextColor.GRAY)));
      player.sendMessage(
          Component.text(
              "  To change its name or other sign text, break and recreate the WarpTarget.",
              NamedTextColor.GRAY));
    } catch (SQLException ex) {
      error(ex);
      player.sendMessage(
          prefix.append(
              Component.text(
                  "Unable to retrieve WarpTarget privacy settings.", NamedTextColor.RED)));
    }
  }

  private void beginCountdown(Player player, Store.Trip route) {
    int seconds = Math.max(1, Math.min(3600, getConfig().getInt("teleport.countdown.seconds", 5)));
    UUID id = player.getUniqueId();
    PendingTeleport pending = new PendingTeleport(player.getLocation().clone(), route, seconds);
    pendingTeleports.put(id, pending);
    showCountdown(player, seconds);
    effects.click(player);
    if (seconds == 1) prepareCountdownDestination(player, pending);
    pending.task =
        Bukkit.getScheduler()
            .runTaskTimer(
                this,
                () -> {
                  if (pendingTeleports.get(id) != pending) return;
                  if (!player.isOnline() || player.isDead()) {
                    cancelCountdown(id, null);
                    return;
                  }
                  if (getConfig().getBoolean("teleport.countdown.cancel-on-movement", true)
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
                    effects.click(player);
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
    if (getConfig().getBoolean("teleport.countdown.show-title", true)) {
      player.showTitle(
          Title.title(
              Component.text("Teleporting...", NamedTextColor.GREEN),
              Component.text(
                  "Please wait " + seconds + " second" + (seconds == 1 ? "" : "s"),
                  NamedTextColor.GRAY),
              Title.Times.times(Duration.ZERO, Duration.ofMillis(1200), Duration.ZERO)));
    }
    if (getConfig().getBoolean("teleport.countdown.show-actionbar", true))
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
      if (getConfig().getBoolean("teleport.countdown.show-title", true)) player.clearTitle();
      if (getConfig().getBoolean("teleport.countdown.show-actionbar", true))
        player.sendActionBar(Component.empty());
      if (message != null) player.sendMessage(message);
    }
  }

  private void cancelCountdown(UUID id, Player player) {
    cancelCountdown(id, player, null);
  }

  private void invalidateTeleport(UUID playerId) {
    activeTeleports.remove(playerId);
    teleportOrigins.remove(playerId);
  }

  private boolean currentTeleport(Player player, UUID token) {
    return isEnabled()
        && player.isOnline()
        && !player.isDead()
        && token.equals(activeTeleports.get(player.getUniqueId()));
  }

  private void failTeleport(Player player, UUID token, String message) {
    if (!currentTeleport(player, token)) return;
    invalidateTeleport(player.getUniqueId());
    player.sendMessage(message);
  }

  private boolean routeUsable(Player player, Store.Trip trip) throws SQLException {
    return store.matchesTrip(trip)
        && !migration.holdsRender(trip.source().position())
        && !migration.holdsRender(trip.target().position())
        && reconciliation.classify(trip.source()) == SignReconciliationService.Condition.VALID
        && player.hasPermission("waybridge.use")
        && (admin(player) || store.allowed(trip.target(), player.getUniqueId()));
  }

  private void performTeleport(Player player, Store.Trip trip) {
    if (!player.isOnline() || player.isDead()) return;
    UUID playerId = player.getUniqueId();
    if (activeTeleports.containsKey(playerId) || submissions.containsKey(playerId)) {
      player.sendMessage("§eYou already have a teleport pending.");
      return;
    }
    UUID token = UUID.randomUUID();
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
      teleportOrigins.put(playerId, player.getLocation().clone());
      loadForDeparture(player, trip, destination, token, true);
    } catch (SQLException | RuntimeException ex) {
      invalidateTeleport(playerId);
      error(ex);
      player.sendMessage("§cWarp lookup failed.");
    }
  }

  private void loadForDeparture(
      Player player, Store.Trip trip, Location destination, UUID token, boolean recheck) {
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
      UUID token,
      boolean recheck,
      Throwable failure) {
    if (!currentTeleport(player, token)) return;
    UUID playerId = player.getUniqueId();
    try {
      if (!routeUsable(player, trip)) {
        failTeleport(player, token, "§cThe Warp, WarpTarget or your access has changed.");
        return;
      }
      Location origin = teleportOrigins.get(playerId);
      if (origin == null
          || (getConfig().getBoolean("teleport.countdown.cancel-on-movement", true)
              && moved(origin, player.getLocation()))) {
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
      Location arrival = safeArrival(destination);
      if (arrival == null && recheck && !missingArrivalChunks(destination, null).isEmpty()) {
        loadForDeparture(player, trip, destination, token, false);
        return;
      }
      if (arrival == null || !search.stillSafe(arrival)) {
        failTeleport(player, token, "§cNo safe arrival location was found near this WarpTarget.");
        effect(player.getLocation(), "failure");
        return;
      }
      // Candidate chunks are loaded. Commit now on the main thread so there
      // is no second asynchronous interval after the final identity check.
      Location departure = player.getLocation().clone();
      boolean ok;
      submissions.put(playerId, new Submission(token, trip, arrival.clone()));
      try {
        ok = player.teleport(arrival, PlayerTeleportEvent.TeleportCause.PLUGIN);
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
      effect(departure, "teleport-departure");
      effect(player.getLocation(), "teleport-arrival");
    } catch (SQLException | RuntimeException ex) {
      getLogger().warning("Warp travel failed: " + ex.getMessage());
      failTeleport(player, token, "§cTeleportation could not be completed.");
    }
  }

  private boolean submitted(UUID id, Location to) {
    Submission submission = submissions.get(id);
    return submission != null && sameDestination(submission.arrival(), to);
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
          && sameDestination(sent.arrival(), event.getTo())
          && routeUsable(player, sent.route())
          && reconciliation.classify(sent.route().target())
              == SignReconciliationService.Condition.VALID
          && search.stillSafe(sent.arrival())) return;
    } catch (SQLException | RuntimeException ex) {
      getLogger().warning("Could not revalidate departure: " + ex.getMessage());
    }
    event.setCancelled(true);
  }

  private static boolean sameDestination(Location a, Location b) {
    return a != null && b != null && a.getWorld() == b.getWorld() && a.distanceSquared(b) < 1.0e-8;
  }

  @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
  public void countdownMove(PlayerMoveEvent event) {
    if (pendingTeleports.isEmpty() && activeTeleports.isEmpty()) return;
    if (!getConfig().getBoolean("teleport.countdown.cancel-on-movement", true)) return;
    UUID id = event.getPlayer().getUniqueId();
    PendingTeleport pending = pendingTeleports.get(id);
    if (pending != null && event.getTo() != null && moved(pending.origin, event.getTo()))
      cancelCountdown(id, event.getPlayer(), "§cTeleport cancelled: you moved.");
    Location origin = teleportOrigins.get(id);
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
        && getConfig().getBoolean("teleport.countdown.cancel-on-damage", true)) {
      cancelCountdown(player.getUniqueId(), player, "§cTeleport cancelled: you took damage.");
      if (activeTeleports.containsKey(player.getUniqueId())) {
        invalidateTeleport(player.getUniqueId());
        player.sendMessage("§cTeleport cancelled: you took damage.");
      }
    }
  }

  @EventHandler
  public void migrationJoin(org.bukkit.event.player.PlayerJoinEvent event) {
    if (migration != null) migration.onPlayerJoin(event.getPlayer());
  }

  @EventHandler
  public void countdownQuit(PlayerQuitEvent event) {
    invalidateTeleport(event.getPlayer().getUniqueId());
    cancelCountdown(event.getPlayer().getUniqueId(), null);
    privacySelections.remove(event.getPlayer().getUniqueId());
    relinkSelections.remove(event.getPlayer().getUniqueId());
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

  @EventHandler(ignoreCancelled = true)
  public void explode(BlockExplodeEvent event) {
    event.blockList().removeIf(b -> at(b) != null || supportsRegisteredSign(b));
  }

  @EventHandler(ignoreCancelled = true)
  public void entityExplode(org.bukkit.event.entity.EntityExplodeEvent event) {
    event.blockList().removeIf(b -> at(b) != null || supportsRegisteredSign(b));
  }

  @EventHandler(ignoreCancelled = true)
  public void piston(BlockPistonExtendEvent event) {
    if (event.getBlocks().stream().anyMatch(b -> at(b) != null || supportsRegisteredSign(b)))
      event.setCancelled(true);
  }

  @EventHandler(ignoreCancelled = true)
  public void pistonRetract(BlockPistonRetractEvent event) {
    if (event.getBlocks().stream().anyMatch(b -> at(b) != null || supportsRegisteredSign(b)))
      event.setCancelled(true);
  }

  @EventHandler(ignoreCancelled = true)
  public void physics(BlockPhysicsEvent event) {
    // The overwhelming majority of physics events are not signs; never query
    // SQLite for them. Wall and hanging signs remain protected.
    if (!signMaterial(event.getBlock().getType())) return;
    long started = System.nanoTime();
    try {
      if (at(event.getBlock()) != null) {
        Block support = signSupport(event.getBlock());
        // Let vanilla detach a sign whose support has vanished. Otherwise
        // preserve the existing registered-sign protection.
        if (support != null && !loaded(support)) return;
        if (support == null || support.getType().isAir())
          queueReconciliation(event.getBlock(), "missing support physics");
        else event.setCancelled(true);
      }
    } finally {
      physicsLookupNanos += System.nanoTime() - started;
      physicsLookups++;
    }
  }

  private void queueChunk(UUID world, int x, int z) {
    // Recorded at commit time. Terrain without registrations needs no SQLite page.
    if (store.hasSigns(world, x, z)) pendingRefreshChunks.put(new ChunkKey(world, x, z), 0L);
  }

  @EventHandler
  public void chunk(ChunkLoadEvent event) {
    UUID world = event.getWorld().getUID();
    int x = event.getChunk().getX(), z = event.getChunk().getZ();
    if (reconciliation != null) reconciliation.onChunkLoad(world, x, z);
    queueChunk(world, x, z);
  }
}
