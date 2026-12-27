package com.iruixos.waybridge;

import static com.iruixos.waybridge.MigrationJournal.*;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Sign;
import org.bukkit.command.CommandSender;

/** Per-registration journal reconciliation. All Bukkit and SQLite work runs on the main thread. */
final class MigrationRecovery {
  enum Action {
    INSTALL,
    FINISH_INSTALL,
    REMOVE,
    FINISH_REMOVAL,
    NO_CHANGE
  }

  private final WayBridge plugin;
  private final Store store;
  final MigrationChunks chunks;
  private final Set<String> reserved = new HashSet<>();
  private final Set<String> held = new HashSet<>();
  private boolean busy;

  MigrationRecovery(WayBridge plugin, Store store) {
    this.plugin = plugin;
    this.store = store;
    chunks = new MigrationChunks(plugin);
  }

  boolean busy() {
    return busy;
  }

  boolean hasPending() {
    return busy || !held.isEmpty();
  }

  boolean holds(String pos) {
    return held.contains(pos) || reserved.contains(pos);
  }

  void startPlanning() {
    busy = true;
  }

  void endPlanning() {
    busy = false;
  }

  void stop() {
    chunks.stop();
    busy = false;
    reserved.clear();
    held.clear();
  }

  // Only the row with this member's unique registration identity is eligible.
  // 'ownRow' false here always means absent; an unrelated row is rejected by check().
  static Action decide(
      boolean undo,
      boolean ownRow,
      boolean original,
      boolean converted,
      boolean applying,
      boolean added,
      boolean removing,
      boolean removed)
      throws IOException {
    if (!original && !converted) throw new IOException("Sign text changed");
    if (!undo) {
      if (removed || removing) throw new IOException("Rollback already started");
      if (ownRow && applying)
        return original && !converted
            ? Action.FINISH_INSTALL
            : (added ? Action.NO_CHANGE : Action.FINISH_INSTALL);
      if (!ownRow && !added && original) return Action.INSTALL;
      throw new IOException("Unexpected registration state during import");
    }
    if (!applying && !added && !ownRow && original)
      return Action.NO_CHANGE; // member never committed
    if (removed) {
      if (!ownRow && original) return Action.NO_CHANGE;
      throw new IOException("Previously restored member changed");
    }
    if (ownRow && (applying || added)) {
      if (!converted && !removing && added) throw new IOException("Migrated sign changed");
      return Action.REMOVE;
    }
    if (!ownRow && removing) return Action.FINISH_REMOVAL;
    if (!ownRow && !added && applying && original)
      return Action.NO_CHANGE; // failed before first DB commit
    throw new IOException("Unexpected registration state during rollback");
  }

  private static MigrationChunks.Key key(Member m) {
    var e = m.entry();
    return new MigrationChunks.Key(e.world(), e.x() >> 4, e.z() >> 4);
  }

  private Action check(Path dir, Member m, boolean undo, Set<String> ownedIds) throws Exception {
    Store.Entry expected = m.entry();
    Location loc = expected.location();
    if (loc == null
        || !loc.isChunkLoaded()
        || !(loc.getBlock().getState() instanceof Sign sign)
        || !sign.getBlockData().getAsString().equals(m.blockData()))
      throw new IOException("Original sign block missing or replaced at " + expected.position());
    if (!undo
        && (expected.kind().equals("TARGET") && WayBridge.netherRoof(loc.getWorld(), expected.y())
            || plugin.unsafeRegistrationSupport(loc.getBlock()) != null)) {
      throw new IOException("Unsafe migration position at " + expected.position());
    }
    if (!undo && expected.kind().equals("WARP")) {
      Store.Entry live = store.target(expected.name());
      if (live != null
          && (!live.owner().equals(expected.targetOwner())
              || !m.targetId().equals(store.targetId(live))
              || store.isPrivate(live) != m.privateTarget()))
        throw new IOException("Migration destination changed at " + expected.position());
    }
    Store.Entry current = store.at(loc);
    if (current != null) {
      if (!current.equals(expected)
          || !m.id().equals(store.registrationId(current))
          || !m.targetId().equals(store.targetId(current)))
        throw new IOException("Registration identity changed at " + expected.position());
      if (current.kind().equals("TARGET") && store.isPrivate(current) != m.privateTarget())
        throw new IOException("Target privacy changed at " + expected.position());
      if (undo && current.kind().equals("TARGET")) {
        if (!store.invites(current).isEmpty())
          throw new IOException("Target invitations changed at " + expected.position());
        for (Store.Entry link : store.links(current.name(), current.owner()))
          if (store.validLink(link, current) && !ownedIds.contains(store.registrationId(link)))
            throw new IOException("New linked sign for " + current.name());
      }
    } else if (!undo && expected.kind().equals("TARGET")) {
      var claim = store.claim(expected.name());
      if (store.target(expected.name()) != null || claim != null && !claim.equals(expected.owner()))
        throw new IOException(
            "Target name now belongs to another registration: " + expected.name());
    }
    List<String> actual = lines(sign);
    try {
      return decide(
          undo,
          current != null,
          actual.equals(m.original()),
          actual.equals(m.converted()),
          marked(dir, m.id() + APPLYING),
          marked(dir, m.id() + ADDED),
          marked(dir, m.id() + REMOVING),
          marked(dir, m.id() + REMOVED));
    } catch (IOException ex) {
      throw new IOException(ex.getMessage() + " at " + expected.position(), ex);
    }
  }

  private void applyMember(Path dir, Member m, boolean undo, Set<String> ownedIds)
      throws Exception {
    Action action = check(dir, m, undo, ownedIds);
    if (action == Action.NO_CHANGE) return;
    Store.Entry entry = m.entry();
    Sign sign = (Sign) Objects.requireNonNull(entry.location()).getBlock().getState();
    if (!undo) {
      mark(dir, m.id() + APPLYING);
      if (action == Action.INSTALL)
        store.addImported(entry, m.privateTarget(), m.id(), m.targetId());
      if (!lines(sign).equals(m.converted())) restore(sign, m.converted());
      mark(dir, m.id() + ADDED);
    } else {
      mark(dir, m.id() + REMOVING);
      if (action == Action.REMOVE) store.remove(entry);
      if (!lines(sign).equals(m.original())) restore(sign, m.original());
      mark(dir, m.id() + REMOVED);
    }
  }

  // Targets precede links on import. Links precede targets on rollback.
  // Recompute this dependency state for each pass, including the actual write pass.
  private boolean deferred(Member member, boolean undo, Set<String> blocked) {
    Store.Entry sign = member.entry();
    boolean target = sign.kind().equals("TARGET");
    if (plugin.mamProtected(Bukkit.getWorld(sign.world()), sign.x(), sign.y(), sign.z())) {
      if (target != undo) blocked.add(member.targetId());
      return true;
    }
    return target == undo && blocked.contains(member.targetId());
  }

  private void reserve(List<Member> members) {
    for (Member m : members) held.add(m.entry().position());
  }

  void process(
      Path dir,
      boolean undo,
      boolean review,
      CommandSender sender,
      Runnable done,
      Consumer<Exception> failed) {
    if (busy) {
      failed.accept(new IOException("Another migration operation is running"));
      return;
    }
    try {
      if (Bukkit.getPluginManager().isPluginEnabled("SignWarpX"))
        throw new IOException("Disable SignWarpX first");
      if (marked(dir, RESTORED)) throw new IOException("Migration already rolled back");
      if (!undo && marked(dir, UNDO))
        throw new IOException("Use the rollback wizard to resume this session");
      List<Member> rows = new ArrayList<>(read(dir));
      rows.sort(Comparator.comparing(m -> m.entry().kind().equals("TARGET") == undo));
      Set<String> ownedIds = new HashSet<>();
      for (Member m : rows) {
        ownedIds.add(m.id());
        reserved.add(m.entry().position());
      }
      busy = true;
      Consumer<Exception> abort =
          ex -> {
            reserved.clear();
            busy = false;
            if ((!marked(dir, IMPORTED) || marked(dir, UNDO)) && !marked(dir, RESTORED))
              reserve(rows);
            failed.accept(ex);
          };
      Set<String> blocked = new HashSet<>(), deferredIds = new HashSet<>();
      chunks.run(
          rows,
          MigrationRecovery::key,
          m -> {
            if (deferred(m, undo, blocked)) deferredIds.add(m.id());
            else check(dir, m, undo, ownedIds);
          },
          () -> {
            if (review) {
              if (!deferredIds.isEmpty()) {
                abort.accept(new IOException("Rollback includes protected signs"));
                return;
              }
              reserved.clear();
              busy = false;
              done.run();
              return;
            }
            blocked.clear();
            deferredIds.clear();
            try {
              if (undo && !marked(dir, UNDO)) {
                File backup =
                    dir.resolve("waybridge-before-rollback-" + System.currentTimeMillis() + ".db")
                        .toFile();
                store.backup(backup);
                mark(dir, UNDO);
              }
            } catch (Exception ex) {
              abort.accept(ex);
              return;
            }
            chunks.run(
                rows,
                MigrationRecovery::key,
                m -> {
                  if (Bukkit.getPluginManager().isPluginEnabled("SignWarpX"))
                    throw new IOException("SignWarpX became active");
                  if (deferred(m, undo, blocked)) deferredIds.add(m.id());
                  else applyMember(dir, m, undo, ownedIds);
                },
                () -> {
                  if (!deferredIds.isEmpty()) {
                    abort.accept(
                        new IOException(
                            deferredIds.size()
                                + " protected or dependent signs deferred; retry after protection clears"));
                    return;
                  }
                  try {
                    mark(dir, undo ? RESTORED : IMPORTED);
                    reserved.clear();
                    for (Member m : rows) held.remove(m.entry().position());
                    busy = false;
                    // Render remaining connected signs against the final database state.
                    Set<String> names = new HashSet<>();
                    for (Member m : rows)
                      if (names.add(m.entry().name()))
                        plugin.refresh(m.entry().name(), m.entry().owner());
                    done.run();
                  } catch (Exception ex) {
                    abort.accept(ex);
                  }
                },
                abort);
          },
          abort);
    } catch (Exception ex) {
      reserved.clear();
      busy = false;
      failed.accept(ex);
    }
  }

  List<Path> pending(Path root) throws IOException {
    List<Path> found = new ArrayList<>();
    if (Files.isDirectory(root))
      try (var children = Files.list(root)) {
        for (Path p : children.sorted().toList())
          if (Files.isRegularFile(p.resolve(PLAN))
              && !marked(p, RESTORED)
              && (!marked(p, IMPORTED) || marked(p, UNDO))) found.add(p);
      }
    return found;
  }

  void resume(Path root) {
    try {
      List<Path> jobs = new ArrayList<>();
      for (Path p : pending(root)) {
        try {
          reserve(read(p));
          jobs.add(p);
        } catch (IOException invalid) {
          plugin
              .getLogger()
              .severe("Recovery paused for " + p.getFileName() + ": " + invalid.getMessage());
        }
      }
      if (!jobs.isEmpty()) Bukkit.getScheduler().runTask(plugin, () -> resumeNext(jobs, 0));
    } catch (IOException ex) {
      plugin.getLogger().severe("Cannot read migration recovery journal: " + ex.getMessage());
    }
  }

  private void resumeNext(List<Path> jobs, int n) {
    if (n == jobs.size()) return;
    Path dir = jobs.get(n);
    boolean undo = marked(dir, UNDO);
    plugin
        .getLogger()
        .info(
            "Checking interrupted " + (undo ? "rollback" : "migration") + " " + dir.getFileName());
    process(
        dir,
        undo,
        false,
        Bukkit.getConsoleSender(),
        () -> {
          plugin.getLogger().info("Recovered " + dir.getFileName());
          resumeNext(jobs, n + 1);
        },
        ex -> {
          plugin
              .getLogger()
              .warning(
                  "Recovery paused for "
                      + dir.getFileName()
                      + ": "
                      + ex.getMessage()
                      + ". Resolve the conflict, then /waybridge migrate recover "
                      + dir.getFileName()
                      + " or use /waybridge migrate rollback.");
          resumeNext(jobs, n + 1);
        });
  }
}
