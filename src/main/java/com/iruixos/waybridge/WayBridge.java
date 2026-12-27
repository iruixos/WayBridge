package com.iruixos.waybridge;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.flags.Flags;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.logging.FileHandler;
import java.util.logging.Formatter;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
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
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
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
  private WarpTravel travel;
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
  private final Set<String> signUpdateWarnings = new java.util.HashSet<>();

  private WayBridgeCommands commands;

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

  boolean loadSettings() {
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
    refreshWorker = Bukkit.getScheduler().runTaskTimer(this, this::processRefreshQueue, 1L, 1L);
    diagnosticWorker = Bukkit.getScheduler().runTaskTimer(this, this::logPerformance, 1200L, 1200L);
    migration = new Migration(this, store);
    reconciliation = new SignReconciliationService(this, store);
    repair = new Repair(this, store, reconciliation);
    travel = new WarpTravel(this, store, reconciliation);
    commands = new WayBridgeCommands(this, store, migration, repair, reconciliation);
    getServer().getPluginManager().registerEvents(this, this);
    getServer().getPluginManager().registerEvents(travel, this);
    migration.resumeJournals();
    for (World world : Bukkit.getWorlds()) {
      for (var chunk : world.getLoadedChunks())
        queueChunk(world.getUID(), chunk.getX(), chunk.getZ());
    }
    Objects.requireNonNull(getCommand("waybridge")).setExecutor(commands);
    Objects.requireNonNull(getCommand("waybridge"))
        .setTabCompleter(new WayBridgeTabCompleter(store));
    logStartupBanner();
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
    if (travel != null) travel.close();
    if (commands != null) commands.clear();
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

  void error(Exception ex) {
    getLogger().severe("Database error: " + ex);
  }

  boolean admin(Player p) {
    return p.isOp() || p.hasPermission("waybridge.admin");
  }

  boolean region(Player p, Location l) {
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

  Store.Entry at(Block b) {
    return store.cachedAt(b.getWorld().getUID(), b.getX(), b.getY(), b.getZ());
  }

  void enqueueSign(Store.Entry entry) {
    if (entry != null) pendingSignRefreshes.put(entry.position(), entry);
  }

  private void processRefreshQueue() {
    if (Bukkit.getCurrentTick() % 1200 == 0) {
      long now = System.currentTimeMillis();
      travel.expire(now);
      commands.expire(now);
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

  void effect(Location loc, String kind) {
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

  Location safeArrival(Location sign) {
    return travel.safeArrival(sign);
  }

  void countdownClick(Player player) {
    effects.click(player);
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

  @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
  public void interact(PlayerInteractEvent event) {
    if (event.getClickedBlock() == null
        || event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return;
    Block clicked = event.getClickedBlock();
    if (event.getAction() == Action.LEFT_CLICK_BLOCK) {
      commands.select(event, clicked);
      return;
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
      commands.showWarpTargetOptions(event.getPlayer(), e);
      return;
    }
    if (!e.kind().equals("WARP")) return;
    travel.start(event.getPlayer(), e);
  }

  @EventHandler
  public void migrationJoin(org.bukkit.event.player.PlayerJoinEvent event) {
    if (migration != null) migration.onPlayerJoin(event.getPlayer());
  }

  @EventHandler
  public void quit(PlayerQuitEvent event) {
    UUID id = event.getPlayer().getUniqueId();
    travel.quit(id);
    commands.quit(id);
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
