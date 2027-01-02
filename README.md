<p align="center">
  <img src="assets/icon.png" alt="WayBridge signpost icon" width="180" height="180" />
</p>

<h1 align="center">WayBridge</h1>

<p align="center">
  <strong>Sign-based travel across your Paper worlds.</strong>
</p>

<p align="center">
  <a href="https://iruixos.com/#plugins/waybridge"><img src="https://flat.badgen.net/badge/website/iruixos.com/00a884" alt="Visit WayBridge on iruixos.com" /></a>
  <a href="https://github.com/iruixos/WayBridge/releases/latest"><img src="https://flat.badgen.net/github/release/iruixos/WayBridge/latest?color=00a884&amp;label=release" alt="Latest published release" /></a>
  <a href="LICENSE"><img src="https://flat.badgen.net/github/license/iruixos/WayBridge?color=f07832" alt="MIT license" /></a>
  <a href="https://github.com/iruixos/WayBridge/releases"><img src="https://flat.badgen.net/github/assets-dl/iruixos/WayBridge/total?color=00a884&amp;label=downloads" alt="GitHub release asset downloads" /></a>
</p>

<p align="center">
  <img src="assets/header.png" alt="Two wooden signposts connected by a trail of light across a river valley and floating islands." width="100%" />
</p>

Name a destination on one sign and put a shortcut to it anywhere else on the server. Connect a public market to every town, or invite a few friends to use a private route home. Right-click a Warp sign to travel, even between worlds.

**WayBridge 1.1.3** runs on **Paper 26.4.1** with **Java 25**. Tested on build 88 beta. Players can use a vanilla **Minecraft Java Edition 26.4.1** client.

[Published downloads](https://github.com/iruixos/WayBridge/releases) · [Installation](#installation-and-updating) · [Your first route](#your-first-route) · [Commands](#commands) · [Release notes](RELEASE-NOTES-1.1.3.md)

**Security update.** A new warp sign must be allowed at the sign and all of its supports. With `respect-worldguard` enabled, check both place and break rights. An explicit denial of `waybridge.admin` applies to operators too.

<img src="assets/section-divider.svg" alt="" width="100%" />

## Your first route

1. At the destination, face the sign towards the landing area and fill in its front using the WarpTarget column below. Leave a dry floor in front with two blocks of air above it and room to walk out. A one-block-wide hallway can work.
2. At the departure point, place a second sign using the Warp column. You can connect more Warp signs to the same target.
3. Right-click the Warp sign with your main hand. Stand still for the five-second countdown. Moving or taking damage cancels the trip by default.

| Sign line | WarpTarget at the destination | Warp at the departure point |
| --- | --- | --- |
| 1 | `[WarpTarget]` or `[WPT]` | `[Warp]` or `[WP]` |
| 2 | `West Gate` | `West Gate` |
| 3 | Leave blank for public access or write `Private` | Leave blank |
| 4 | Leave blank | Leave blank |

The short headers fit hanging signs. Names are unique across the server and ignore case. Use up to 16 letters from A to Z, digits, spaces, underscores or hyphens. WayBridge fills in the owner and status. Targets show their link count. A departure sign shows the destination world, `Private` or `Target missing`. Travel stays on the same Paper server.

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Privacy and ownership

**Private controls access.** Anyone can still see target names and coordinates with `/waybridge list`. To change an existing target, run `/waybridge private` or `/waybridge public` and left-click it within 30 seconds.

A target owner can invite players already known to the server. Write multiword target names without quotes. The final word in an invitation is the player name.

```text
/waybridge invite West Gate Alex
/waybridge invites West Gate
/waybridge uninvite West Gate Alex
```

Invitations allow travel and the creation of connecting signs, subject to the usual permissions. Revoking access takes effect immediately, even if an unloaded sign still shows its old label. Existing signs remain in place. An invitee owns any Warp sign they create.

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Removing or replacing a sign

Break the sign itself first. Its creator or an administrator can remove it. A target owner can also remove a Warp currently linked to their target. WayBridge protects both faces against edits, including edits by the owner. Supports, both halves of a supporting bed and their floors are protected against direct breaks. Pistons and explosions also respect protected blocks. TNT and straw beds cannot serve as supports. A falling block can still take a sign with it.

When a target disappears, its departure signs keep the original identity and reserve the name for that owner. To reconnect one, the same owner must first replace the target. Run `/waybridge relink` and left-click the disconnected Warp within 30 seconds. The Warp owner, target owner or an administrator can relink with appropriate access and build permission. Reusing a name under a different owner never transfers existing links.

<img src="assets/section-divider.svg" alt="" width="100%" />

## Installation and updating

This release includes a detached Ed25519 signature. For a manual install, keep `waybridge-1.1.3.jar.sig` beside `waybridge-1.1.3.jar` in `plugins/` for VanillaPlusSuite’s verified plugin list. [iruixos Courier](https://github.com/iruixos/Courier) verifies and retains the signature when it stages an update.

1. Stop Paper. Back up every world and the entire `plugins/WayBridge/` folder together. Keep the old server and plugin versions with that backup.
2. Put **`waybridge-1.1.3.jar`** in `plugins/`. Remove the previous WayBridge JAR. Keep `data.db`, `config.yml` and all backup and recovery folders in place.
3. Start Paper 26.4.1 on Java 25. Check the console for `WayBridge v1.1.3` and the expected target and sign counts. Compare custom settings with the [default configuration](src/main/resources/config.yml).
4. Test one public and one private route. For a 26.3 upgrade, include a destination in a different world that nobody has visited since the upgrade.

A new installation creates its settings and SQLite database on startup. An unreadable configuration or inconsistent target access record stops activation. Preserve the files and check the console before restarting. To revert a world upgrade, restore the matching worlds, data, JARs and server from the same stopped-server backup.

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Safe arrival

WayBridge starts directly in front of the WarpTarget and looks for a spot with a clear view of the sign. You arrive facing it. Both searches stay on the front side, including for hanging signs. A wall, glass or a solid gate frame can block the view. If the only safe floor is behind the sign or through a wall, the trip stops. The default search extends five blocks horizontally and eight vertically.

**You can cover a WarpTarget with a trapdoor.** Place a dry trapdoor directly in front of the sign at the same height and fold it upright, parallel to the writing. Leave clear floor beyond it. WayBridge looks past that cover without moving it. Other obstructions still block the view, and the trapdoor takes up space when checking where you can stand and walk.

1. **A clear 1×1 spot comes first.** You need dry footing and two blocks of air. WayBridge checks all eight neighbours for hazards such as lava, fire and exposed drops. Solid walls can guard the sides of a narrow passage.
2. **You need a way out.** The route must lead to two more walkable blocks. It can turn a corner and go up or down one block at a time with enough headroom. A diagonal gap or a single step out and back won’t count.
3. **A 2×2 platform is the fallback.** If no 1×1 spot passes those checks, WayBridge looks for a visible platform with four safe, level spaces and headroom.

Full blocks, dirt paths, farmland and **every dry slab material** can support a landing or a walking step. That includes bottom, top and double slabs made from wood, stone bricks, deepslate and other materials. Your feet land on the actual surface. Waterlogged slabs, stairs and trapdoors do not qualify as floors.

Look at a registered sign within six blocks and run `/waybridge inspect` to preview the landing coordinates and floor material. For a covered target, you can inspect a linked Warp sign. The preview uses terrain already loaded on the server. WayBridge checks the sign, view, floor and exit again during the teleport. If the destination becomes unsafe, travel stops without starting the cooldown.

Both searches keep the player inside the world border. Nether targets and arrivals at or above Y 128 are blocked for everyone. Older targets there remain available for inspection.

The plugin can upgrade already-saved chunks from 26.3 when Paper reports them as `OUTDATED`. It skips missing or partially generated chunks. If the route changes, access is revoked, terrain is unavailable or no safe landing remains, travel stops. The default cooldown is three seconds after a successful trip.

<img src="assets/section-divider.svg" alt="" width="100%" />

## Commands

| Command | Action |
| --- | --- |
| `/waybridge` or `/waybridge help [page]` | Open the two-page in-game guide. |
| `/waybridge list` | Show all targets and coordinates, including private ones. |
| `/waybridge inspect` | Look at a sign within six blocks to check its registration, link and access. Players with travel access can preview the landing coordinates and floor in loaded chunks. |
| `/waybridge private` or `/waybridge public` | Left-click a target to change access. |
| `/waybridge invite <target> <player>` | Grant private access. |
| `/waybridge uninvite <target> <player>` | Revoke access. |
| `/waybridge invites <target>` | List invitations for a target you manage. |
| `/waybridge relink` | Select a disconnected departure sign. |

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Administrator commands

| Command | Action |
| --- | --- |
| `/waybridge reload` | Validate and load settings. A failed reload keeps the working configuration. |
| `/waybridge reservation info <name>` | Check the owner and remaining links for a reserved name. |
| `/waybridge reservation clear <name>` | Preview release of an inactive name. Confirm within 30 seconds. Existing signs and ownership stay intact. |
| `/waybridge repair scan`, `list` or `cleanup` | Inspect loaded signs, review findings or preview a cleanup. |
| `/waybridge migrate` | Open guided SignWarpX discovery and import. |
| `/waybridge migrate status` or `cancel` | Check progress or stop discovery. |
| `/waybridge migrate rollback` | Review eligible migration backups for rollback. |
| `/waybridge migrate recover <backup-id>` | Retry an interrupted import or rollback after resolving the conflict. |

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Permissions

| Permission | Default | Allows |
| --- | --- | --- |
| `waybridge.create.target` | Everyone | Register destination signs |
| `waybridge.create.warp` | Everyone | Register departure signs for accessible targets |
| `waybridge.use` | Everyone | Travel through Warp signs |
| `waybridge.admin` | Operators | Manage routes and invitations, override private access, run administrator commands |

<img src="assets/section-divider.svg" alt="" width="100%" />

## Configuration

Edit [config.yml](src/main/resources/config.yml) in the server’s `plugins/WayBridge/` directory. Existing files inherit defaults for omitted keys in memory. Keep whole numbers unquoted and use `true` or `false` for switches.

| Setting | Default | Purpose |
| --- | --- | --- |
| `max-name-length` | 16 | Limit new target names to 1–16 characters. |
| `teleport.countdown.seconds` | 5 | Use zero for immediate departure. Movement, damage, titles, action bars and the click sound have separate switches. |
| `teleport-cooldown-seconds` | 3 | Minimum delay between successful trips per player. |
| `teleport.safe-arrival` | 5 horizontal, 8 vertical | Search radii in blocks, capped at 8 horizontal and 16 vertical. |
| `respect-worldguard` | `true` | Check build, place and break rights for the sign and its supports. |
| `effects` | Enabled | Configure sounds and particles for sign changes and travel. Use `NONE` to disable an individual effect. |
| `performance` | 1 chunk page and 4 sign refreshes per tick | Control background work. The default pending sign limit is 4,096. |
| `performance.diagnostics` | `false` | Restart to change logging. Writes 60-second totals to `logs/WayBridge/diagnostics-0.log` with three rotating 2 MiB files. |

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Repair and recovery

Back up worlds and plugin data before cleanup or migration. Direct world edits by another plugin can bypass normal block events.

1. Run `/waybridge repair scan`. It checks loaded chunks without loading more terrain.
2. Run `/waybridge repair list` to see up to 25 findings. Inspect conflicts manually. Load any areas you need to check and scan again.
3. Run `/waybridge repair cleanup` to preview missing entries. Confirmation expires in 60 seconds. WayBridge checks registration identities again, saves a SQLite backup under `plugins/WayBridge/repair-backups/` and removes only entries that are still missing. World blocks, conflicting signs and unloaded locations remain untouched.

When WayBridge witnesses environmental damage, it verifies the sign before removing a registration. If the chunk unloads, verification can resume on its next load. A restart clears in-memory checks. A missing sign first noticed during a routine refresh is logged for review.

<img src="assets/subsection-divider.svg" alt="" width="100%" />

### Migrating from SignWarpX

1. Make a separate backup. Disable SignWarpX before applying changes and keep its database in place. Check `migration.signwarpx-database`, normally `plugins/SignWarpX/database/data.db`. WayBridge opens the source read-only.
2. Run `/waybridge migrate` and select SignWarpX. Start with loaded chunks. A full scan requires in-game confirmation within 60 seconds. It can be expensive on large worlds. The default is two chunks per tick and up to four outstanding reads. Scans request existing terrain only. Check the unavailable chunk and warning counts before proceeding.
3. Review the discovery results. Ambiguous names, unresolved owners and dependent links are skipped. When the database is absent, only identifiable legacy signs qualify. Recovered targets default to private when privacy is unavailable. If a database exists but cannot be read, fix it and rescan.
4. Apply the reviewed conversion. WayBridge checks the source and both sign faces again and stores backups and a journal under `plugins/WayBridge/migration-backups/`. If a conflict pauses recovery, preserve the journal, resolve the reported conflict, then use `/waybridge migrate recover <backup-id>`.

A restart can resume a journalled import or confirmed rollback. Use `/waybridge migrate rollback` to review eligible sessions. The final confirmation expires in two minutes. Later edits, changed invitations or new links can prevent rollback. Older sessions with incomplete records may require a manual restore.

<img src="assets/section-divider.svg" alt="" width="100%" />

## Integrations

WayBridge runs on its own. With WorldGuard installed, a failed build check prevents the change. Mark & Mantle can protect infrastructure, and VanillaPlusSuite can check registrations before opening an editor. Superintendent can prepare saved chunks during the last second of a countdown. Ordinary departure still works if preparation is unavailable or declined.

When Nexora provides gate checks, WayBridge avoids landing inside or looking through active gates. A gate opening also cannot count as a step along the way out.

Call the following methods on the enabled plugin instance on the primary server thread.

| Method | Returns true for |
| --- | --- |
| `isRegisteredSign(Block)` | A registered sign, including a disconnected Warp |
| `isRegisteredSignOrSupport(Block)` | A registration or its protected physical support |
| `hasRegisteredSigns(World, BoundingBox)` | A volume that intersects a registration with a one-block margin |
| `hasProtectedBlocks(World, BoundingBox)` | The same placement check for structure integrations |

<img src="assets/section-divider.svg" alt="" width="100%" />

## Build and verify

Use JDK 25 and Maven. The [POM](pom.xml) pins the Paper API to `26.4.1.build.88-beta` and supplies the version for the JAR and [plugin descriptor](src/main/resources/plugin.yml). No local Superintendent build is required.

```bash
mvn clean verify
python3 tools/verify-release.py --tag release-1.1.3
```

To prepare the release from a clean, committed `main` checkout, use Git and Python 3.10 or newer.

```bash
python3 tools/verify-release.py --build --tag release-1.1.3
```

This builds the exact Git archive and checks the proposed tag, metadata, Java target, resources and classes. It writes `target/waybridge-1.1.3.jar` and `target/waybridge-1.1.3-source.zip` and prints their SHA-256 checksums. An existing local tag must identify the same commit. Tagging and publication are separate steps.

[Release notes](RELEASE-NOTES-1.1.3.md) · [Earlier versions](RELEASE_NOTES.md) · [MIT licence](LICENSE)
