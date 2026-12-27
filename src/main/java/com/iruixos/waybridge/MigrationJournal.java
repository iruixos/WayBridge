package com.iruixos.waybridge;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;

/** Immutable import intentions are published before any DB or world mutation. */
final class MigrationJournal {
  static final String PLAN = "migration-plan-v2.tsv";
  static final String IMPORTED = "import-complete";
  static final String UNDO = "rollback-started";
  static final String RESTORED = "rollback-complete.txt";
  static final String APPLYING = ".applying",
      ADDED = ".added",
      REMOVING = ".removing",
      REMOVED = ".removed";

  record Member(
      Store.Entry entry,
      String id,
      String targetId,
      boolean privateTarget,
      String blockData,
      List<String> original,
      List<String> converted) {
    Member {
      identifier(id);
      identifier(targetId);
      if (!Set.of("TARGET", "WARP").contains(entry.kind())
          || original.size() != 8
          || converted.size() != 8) throw new IllegalArgumentException("Invalid migration member");
      if (entry.name().isBlank()
          || !WayBridge.validName(entry.name(), 16)
          || blockData.isBlank()
          || ("TARGET".equals(entry.kind())
              ? entry.targetOwner() != null
              : !entry.owner().equals(entry.targetOwner())))
        throw new IllegalArgumentException("Invalid migration ownership or sign");
      original = List.copyOf(original);
      converted = List.copyOf(converted);
    }
  }

  private static UUID identifier(String text) {
    UUID value = UUID.fromString(text);
    if (!value.toString().equalsIgnoreCase(text))
      throw new IllegalArgumentException("Non-canonical identity");
    return value;
  }

  static List<Component> renderFront(
      String header,
      String name,
      String owner,
      boolean target,
      int links,
      boolean connected,
      boolean privacy,
      String worldName) {
    NamedTextColor color =
        !target && !connected
            ? NamedTextColor.RED
            : privacy
                ? NamedTextColor.LIGHT_PURPLE
                : target && !connected ? NamedTextColor.YELLOW : NamedTextColor.GREEN;
    String status =
        target
            ? (privacy ? "Private (" + links + ")" : links + " linked")
            : !connected ? "Target missing" : privacy ? "Private" : worldName;
    return List.of(
        Component.text(header, color),
        Component.text(name),
        Component.text(owner),
        Component.text(status, privacy ? NamedTextColor.DARK_PURPLE : NamedTextColor.BLACK));
  }

  static List<String> lines(Sign sign) {
    List<String> lines = new ArrayList<>(8);
    for (Side side : List.of(Side.FRONT, Side.BACK))
      for (int i = 0; i < 4; i++)
        lines.add(GsonComponentSerializer.gson().serialize(sign.getSide(side).line(i)));
    return List.copyOf(lines);
  }

  static void restore(Sign sign, List<String> lines) throws IOException {
    for (Side side : List.of(Side.FRONT, Side.BACK))
      for (int i = 0; i < 4; i++)
        sign.getSide(side)
            .line(
                i,
                GsonComponentSerializer.gson()
                    .deserialize(lines.get((side == Side.FRONT ? 0 : 4) + i)));
    if (!sign.update(false, false)
        || !(sign.getBlock().getState() instanceof Sign live)
        || !lines(live).equals(lines))
      throw new IOException("Sign update could not be verified at " + sign.getLocation());
  }

  static void save(Path folder, List<Member> members) throws IOException {
    StringBuilder data = new StringBuilder("# WayBridge migration plan v2\n");
    for (Member m : members) {
      Store.Entry e = m.entry();
      List<String> fields =
          new ArrayList<>(
              List.of(
                  e.kind(),
                  e.name(),
                  e.owner().toString(),
                  e.world().toString(),
                  Integer.toString(e.x()),
                  Integer.toString(e.y()),
                  Integer.toString(e.z()),
                  m.id(),
                  m.targetId(),
                  Boolean.toString(m.privateTarget()),
                  m.blockData()));
      fields.addAll(m.original());
      fields.addAll(m.converted());
      for (int i = 0; i < fields.size(); i++) {
        if (i > 0) data.append('\t');
        data.append(
            Base64.getEncoder().encodeToString(fields.get(i).getBytes(StandardCharsets.UTF_8)));
      }
      data.append('\n');
    }
    data.append("COMPLETE\t").append(members.size()).append('\n');
    publish(folder.resolve(PLAN), data.toString());
  }

  static List<Member> read(Path folder) throws IOException {
    List<String> rows = Files.readAllLines(folder.resolve(PLAN), StandardCharsets.UTF_8);
    if (rows.size() < 3
        || !rows.getFirst().equals("# WayBridge migration plan v2")
        || !rows.getLast().equals("COMPLETE\t" + (rows.size() - 2)))
      throw new IOException("Incomplete migration plan in " + folder);
    List<Member> members = new ArrayList<>();
    Set<String> ids = new HashSet<>(), positions = new HashSet<>();
    var targetNames = new java.util.HashMap<String, Member>();
    var targetIds = new HashSet<String>();
    try {
      for (int n = 1; n < rows.size() - 1; n++) {
        List<String> f =
            java.util.Arrays.stream(rows.get(n).split("\t", -1))
                .map(s -> new String(Base64.getDecoder().decode(s), StandardCharsets.UTF_8))
                .toList();
        if (f.size() != 27 || !Set.of("false", "true").contains(f.get(9)))
          throw new IllegalArgumentException("Invalid fields");
        UUID owner = identifier(f.get(2));
        Store.Entry e =
            new Store.Entry(
                f.get(0),
                f.get(1),
                owner,
                identifier(f.get(3)),
                Integer.parseInt(f.get(4)),
                Integer.parseInt(f.get(5)),
                Integer.parseInt(f.get(6)),
                f.get(0).equals("TARGET") ? null : owner);
        Member m =
            new Member(
                e,
                f.get(7),
                f.get(8),
                Boolean.parseBoolean(f.get(9)),
                f.get(10),
                f.subList(11, 19),
                f.subList(19, 27));
        if (!ids.add(m.id()) || !positions.add(e.position()))
          throw new IllegalArgumentException("Duplicate member");
        if (e.kind().equals("TARGET")
            && (!targetIds.add(m.targetId())
                || targetNames.putIfAbsent(e.name().toLowerCase(java.util.Locale.ROOT), m) != null))
          throw new IllegalArgumentException("Ambiguous target in migration plan");
        // A malformed text component must be detected before any registration is changed.
        for (String line : m.original()) GsonComponentSerializer.gson().deserialize(line);
        for (String line : m.converted()) GsonComponentSerializer.gson().deserialize(line);
        members.add(m);
      }
      for (Member m : members) {
        Member target = targetNames.get(m.entry().name().toLowerCase(java.util.Locale.ROOT));
        if (target != null
            && (!m.targetId().equals(target.targetId())
                || !m.entry().owner().equals(target.entry().owner())
                || m.privateTarget() != target.privateTarget()))
          throw new IllegalArgumentException("Inconsistent migration link");
      }
    } catch (RuntimeException ex) {
      throw new IOException("Invalid migration plan in " + folder, ex);
    }
    return List.copyOf(members);
  }

  static boolean marked(Path folder, String key) {
    return Files.isRegularFile(folder.resolve(key));
  }

  static void mark(Path folder, String key) throws IOException {
    if (!marked(folder, key)) publish(folder.resolve(key), "committed\n");
  }

  private static void publish(Path dest, String value) throws IOException {
    Path tmp = Files.createTempFile(dest.getParent(), ".journal-", ".tmp");
    try {
      try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
        ByteBuffer data = StandardCharsets.UTF_8.encode(value);
        while (data.hasRemaining()) channel.write(data);
        channel.force(true);
      }
      Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
      // Directory fsync is supported by Unix. Windows locks directory handles.
      try (FileChannel dir = FileChannel.open(dest.getParent(), StandardOpenOption.READ)) {
        dir.force(true);
      } catch (java.nio.file.AccessDeniedException | UnsupportedOperationException ignored) {
      }
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private MigrationJournal() {}
}
