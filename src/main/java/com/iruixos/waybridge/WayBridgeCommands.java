package com.iruixos.waybridge;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.block.Sign;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerInteractEvent;

/**
 * Command dispatch and time-limited click selections. Never grants a permission by tab completion.
 */
final class WayBridgeCommands implements CommandExecutor {
  private final WayBridge plugin;
  private final Store store;
  private final Migration migration;
  private final Repair repair;
  private final SignReconciliationService reconciliation;

  WayBridgeCommands(
      WayBridge plugin,
      Store store,
      Migration migration,
      Repair repair,
      SignReconciliationService reconciliation) {
    this.plugin = plugin;
    this.store = store;
    this.migration = migration;
    this.repair = repair;
    this.reconciliation = reconciliation;
  }

  @Override
  public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
    String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
    switch (action) {
      case "help" -> help(sender, args);
      case "list" -> list(sender);
      case "inspect" -> inspect(sender);
      case "public", "private" -> privacy(sender, args);
      case "relink" -> relink(sender);
      case "invite", "invites", "uninvite" -> invite(sender, args);
      case "repair", "reservation", "migrate", "reload" -> {
        if (!sender.hasPermission("waybridge.admin")) {
          sender.sendMessage("§cAdministrator permission required.");
          return true;
        }
        switch (action) {
          case "reservation" -> reservationCommand(sender, args);
          case "migrate" -> migration.command(sender, Arrays.copyOfRange(args, 1, args.length));
          case "repair" -> repair.command(sender, Arrays.copyOfRange(args, 1, args.length));
          case "reload" ->
              sender.sendMessage(
                  plugin.loadSettings()
                      ? "§aWayBridge configuration reloaded."
                      : "§cInvalid config.yml. Previous settings are still active. See the console.");
        }
      }
      default -> sender.sendMessage("§cUnknown WayBridge command. Use /waybridge help.");
    }
    return true;
  }

  void clear() {
    privacySelections.clear();
    relinkSelections.clear();
    pendingReservations.clear();
  }

  void quit(UUID id) {
    privacySelections.remove(id);
    relinkSelections.remove(id);
    pendingReservations.remove(id.toString());
  }

  void expire(long now) {
    privacySelections.values().removeIf(selection -> selection.expiresAt() < now);
    relinkSelections.values().removeIf(expiry -> expiry < now);
    pendingReservations.values().removeIf(reservation -> reservation.expiresAt() < now);
  }

  private record PrivacySelection(boolean makePrivate, long expiresAt) {}

  private final Map<UUID, PrivacySelection> privacySelections = new HashMap<>();
  private final Map<UUID, Long> relinkSelections = new HashMap<>();

  private void help(CommandSender sender, String[] args) {
    int page = 1;
    if (args.length > 1)
      try {
        page = Integer.parseInt(args[1]);
      } catch (NumberFormatException ignored) {
      }
    sendHelp(sender, page);
  }

  private void relink(CommandSender sender) {
    if (!(sender instanceof Player p)) {
      sender.sendMessage("§cA player must select the sign.");
      return;
    }
    privacySelections.remove(p.getUniqueId());
    relinkSelections.put(p.getUniqueId(), System.currentTimeMillis() + 30000);
    p.sendMessage(
        Component.text("[WayBridge]: ", NamedTextColor.AQUA)
            .append(
                Component.text(
                    "Left-click an orphaned Warp sign within 30 seconds to relink it to the current WarpTarget.",
                    NamedTextColor.WHITE)));
  }

  private void privacy(CommandSender sender, String[] args) {
    if (!(sender instanceof Player p)) {
      sender.sendMessage("§cA player must select the sign.");
      return;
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
  }

  private void invite(CommandSender sender, String[] args) {
    if (!(sender instanceof Player p)) {
      sender.sendMessage("§cPlayer command only.");
      return;
    }
    boolean listing = args[0].equalsIgnoreCase("invites");
    if (args.length < (listing ? 2 : 3)) {
      p.sendMessage("§cUsage: /waybridge " + args[0] + " <target>" + (listing ? "" : " <player>"));
      return;
    }
    try {
      String targetName = InviteArguments.target(args, listing);
      Store.Entry target = store.target(targetName);
      if (target == null) {
        p.sendMessage("§cWarpTarget not found.");
        return;
      }
      if (!target.owner().equals(p.getUniqueId()) && !plugin.admin(p)) {
        p.sendMessage("§cOnly the target owner may manage invitations.");
        return;
      }
      if (!listing && migration.holdsRender(target.position())) {
        p.sendMessage("§cTarget awaiting migration recovery.");
        return;
      }
      if (listing) {
        List<UUID> invited = store.invites(target);
        p.sendMessage(
            "§b[WayBridge]: §fInvitations for §5\"" + target.name() + "\"§f: " + invited.size());
        for (UUID id : invited)
          p.sendMessage(
              "§7• §f"
                  + Objects.requireNonNullElse(
                      Bukkit.getOfflinePlayer(id).getName(), id.toString()));
      } else {
        org.bukkit.OfflinePlayer player = Bukkit.getOfflinePlayerIfCached(args[args.length - 1]);
        if (player == null) {
          p.sendMessage("§cPlayer not found in the server's profile cache. They must join first.");
          return;
        }
        if (player.getUniqueId().equals(target.owner())) {
          p.sendMessage("§cThe target owner already has access.");
          return;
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
                .append(Component.text("\"" + target.name() + "\"", NamedTextColor.DARK_PURPLE)));
      }
    } catch (SQLException ex) {
      plugin.error(ex);
      p.sendMessage("§cCould not update invitations.");
    }
  }

  private void list(CommandSender sender) {
    var targets = store.targets();
    sender.sendMessage(
        Component.text("[WayBridge] ", NamedTextColor.AQUA)
            .append(
                Component.text(
                    "Registered WarpTargets (" + targets.size() + "):", NamedTextColor.WHITE)));
    if (targets.isEmpty()) sender.sendMessage("§7No WarpTargets are registered.");
    for (Store.Entry e : targets)
      sender.sendMessage("§7• §5" + e.name() + " §7(" + e.x() + ", " + e.y() + ", " + e.z() + ")");
  }

  private void inspect(CommandSender sender) {
    if (!(sender instanceof Player p)) {
      sender.sendMessage("§cThis command requires a player.");
      return;
    }
    Block b = p.getTargetBlockExact(6);
    if (b == null) {
      p.sendMessage("§cLook at a registered sign within 6 blocks.");
      return;
    }
    try {
      Store.Entry e = store.at(b.getLocation());
      if (e == null) {
        p.sendMessage("§cNot a registered WayBridge sign.");
        return;
      }
      p.sendMessage(
          Component.text("[WayBridge] ", NamedTextColor.AQUA)
              .append(
                  Component.text(
                      (e.kind().equals("TARGET") ? "WarpTarget" : "Warp") + " ",
                      NamedTextColor.WHITE))
              .append(Component.text("\"" + e.name() + "\"", NamedTextColor.DARK_PURPLE)));
      p.sendMessage(
          "§7Physical source: §f"
              + reconciliation.classify(e).name().toLowerCase(Locale.ROOT)
              + " §7| Registration: §fpresent");
      Store.Entry target = e.kind().equals("TARGET") ? e : store.cachedTarget(e.name());
      boolean linked = target != null && (e.kind().equals("TARGET") || store.validLink(e, target));
      p.sendMessage("§7Link identity: §f" + (linked ? "current" : "missing or changed"));
      if (!linked) return;
      boolean allowed =
          p.hasPermission("waybridge.use")
              && (plugin.admin(p) || store.allowed(target, p.getUniqueId()));
      p.sendMessage("§7Travel access: §f" + (allowed ? "allowed" : "denied"));
      if (!allowed) return;
      p.sendMessage("§7Owner UUID: §f" + e.owner());
      p.sendMessage("§7Sign coordinates: §f" + e.x() + ", " + e.y() + ", " + e.z());
      if (e.kind().equals("TARGET"))
        p.sendMessage("§7Linked Warp signs: §f" + store.linkedCount(e));
      var status = reconciliation.classify(target);
      p.sendMessage("§7Physical destination: §f" + status.name().toLowerCase(Locale.ROOT));
      if (status == SignReconciliationService.Condition.VALID) {
        Location landing = plugin.safeArrival(target.location());
        p.sendMessage(
            "§7Landing in loaded chunks: §f" + (landing == null ? "none found" : "available"));
      } else p.sendMessage("§7Landing: §fnot checked");
    } catch (SQLException ex) {
      plugin.error(ex);
      p.sendMessage("§cUnable to inspect this sign.");
    }
  }

  void select(PlayerInteractEvent event, Block clicked) {
    Player p = event.getPlayer();
    Long relinkUntil = relinkSelections.get(p.getUniqueId());
    if (relinkUntil != null) {
      event.setCancelled(true);
      if (System.currentTimeMillis() > relinkUntil) {
        relinkSelections.remove(p.getUniqueId());
        p.sendMessage("§cWarp relink selection expired.");
        return;
      }
      Store.Entry warp = plugin.at(clicked);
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
            && !plugin.admin(p)) {
          p.sendMessage(
              "§cOnly the Warp sign owner, WarpTarget owner, or an administrator can relink this sign.");
          return;
        }
        if (!store.allowed(target, p.getUniqueId()) && !plugin.admin(p)) {
          p.sendMessage("§cYou do not have access to this private WarpTarget.");
          return;
        }
        if (!plugin.region(p, clicked.getLocation())) {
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
        if (!WayBridge.warpHeader(plain.serialize(front.line(0)).trim())
            || !plain.serialize(front.line(1)).trim().equalsIgnoreCase(warp.name())) {
          p.sendMessage("§cThe sign no longer matches its registration.");
          return;
        }
        if (!store.relink(warp, target)) {
          p.sendMessage("§cUnable to relink; the sign may already be connected.");
          return;
        }
        relinkSelections.remove(p.getUniqueId());
        plugin.enqueueSign(warp);
        plugin.enqueueSign(target);
        p.sendMessage(
            Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                .append(Component.text("Relinked Warp sign to ", NamedTextColor.WHITE))
                .append(Component.text("\"" + target.name() + "\"", NamedTextColor.DARK_PURPLE))
                .append(Component.text(".", NamedTextColor.WHITE)));
      } catch (SQLException ex) {
        plugin.error(ex);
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
      Store.Entry chosen = plugin.at(clicked);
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
      if (!chosen.owner().equals(p.getUniqueId()) && !plugin.admin(p)) {
        p.sendMessage("§cYou do not own that WarpTarget.");
        return;
      }
      if (!plugin.region(p, clicked.getLocation())) {
        p.sendMessage("§cRegion protection prevents this change.");
        return;
      }
      try {
        store.setPrivate(chosen, selection.makePrivate());
        privacySelections.remove(p.getUniqueId());
        plugin.refresh(chosen.name(), chosen.owner());
        p.sendMessage(
            Component.text("[WayBridge]: ", NamedTextColor.AQUA)
                .append(Component.text("WarpTarget ", NamedTextColor.WHITE))
                .append(Component.text("\"" + chosen.name() + "\"", NamedTextColor.DARK_PURPLE))
                .append(
                    Component.text(
                        " is now " + (selection.makePrivate() ? "private" : "public") + ".",
                        NamedTextColor.WHITE)));
      } catch (SQLException ex) {
        plugin.error(ex);
        p.sendMessage("§cUnable to change privacy.");
      }
      return;
    }
  }

  void showWarpTargetOptions(Player player, Store.Entry target) {
    Component prefix = Component.text("[WayBridge]: ", NamedTextColor.AQUA);
    Component warpName = Component.text("\"" + target.name() + "\"", NamedTextColor.DARK_PURPLE);
    // Right-click never opens the vanilla editor on registered WayBridge signs.
    if (!target.owner().equals(player.getUniqueId()) && !plugin.admin(player)) {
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
      plugin.error(ex);
      player.sendMessage(
          prefix.append(
              Component.text(
                  "Unable to retrieve WarpTarget privacy settings.", NamedTextColor.RED)));
    }
  }

  private record PendingReservation(
      String name, UUID owner, int links, UUID token, long expiresAt) {}

  private final Map<String, PendingReservation> pendingReservations = new HashMap<>();

  private static String reservationActor(CommandSender sender) {
    return sender instanceof Player p ? p.getUniqueId().toString() : "console:" + sender.getName();
  }

  private void reservationMessage(CommandSender sender, String message) {
    sender.sendMessage(
        Component.text("[WayBridge]: ", NamedTextColor.AQUA)
            .append(Component.text(message, NamedTextColor.WHITE)));
  }

  private void reservationCommand(CommandSender sender, String[] args) {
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
        plugin
            .getLogger()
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
      if (!WayBridge.validName(name, 16)) {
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
      plugin.error(ex);
      reservationMessage(sender, "Unable to inspect or update the reservation; check server logs.");
    }
  }

  private void helpLine(CommandSender sender, String command, String description) {
    sender.sendMessage(
        Component.text("  " + command, NamedTextColor.AQUA)
            .append(Component.text("  — " + description, NamedTextColor.GRAY)));
  }

  private void sendHelp(CommandSender sender, int requestedPage) {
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
}
