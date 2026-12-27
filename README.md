# WayBridge

**1.0.12-dev.3** · Paper 26.4.1 build 88 beta · Java 25

**Protected, sign-based teleportation for Minecraft Paper.** Create named destinations, link Warp signs anywhere on the same server, and travel between worlds with public or invitation-only access.

**Requirements:** Paper 26.4.1 · Java 25 · Optional WorldGuard integration · Maven for building from source.

## Features

- **Sign-based travel:** `[WarpTarget]` or `[WPT]` destinations and multiple `[Warp]` or `[WP]` links per target.
- **Cross-world teleportation:** Travel between loaded worlds on the same Paper backend, including the Overworld, Nether, and End. Cross-server travel through a proxy is not supported.
- **Nether roof protection:** WayBridge rejects Nether WarpTargets at Y=128 or above and will never select an above-roof arrival location, including for existing targets or administrator teleports.
- **Safe arrival:** Revalidates destination signs and permissions, loads existing destination chunks asynchronously, then commits travel on the server thread after checking both registrations and the landing area.
- **Public and private targets:** Public by default; private targets can invite known players to use and create Warp signs. Private Warp signs display `Private` on line 4; public signs display the destination world name.
- **Persistent ownership:** UUID-based identities and SQLite storage protect sign registrations. Recreating a target with the same name does not automatically adopt orphaned links.
- **Orphan recovery:** Authorized owners can relink orphaned Warp signs with `/waybridge relink`.
- **Configurable countdown and effects:** Title/actionbar countdown, cancellation on movement or damage, sound and particle feedback.
- **Protection and integration:** Prevents unauthorized modification/destruction; respects WorldGuard build permissions when enabled, and exposes `isRegisteredSign(Block)` for integrations such as VanillaPlusSuite.
- **SignWarpX migration:** Guided migration wizard with previews, backups, progress indicators, and guided rollback for eligible new migrations.
- **Performance controls:** Rate-limited chunk sign synchronization, optional rotating diagnostics under `logs/WayBridge/`, and command tab completion.
- **Registration integrity:** Protects supporting blocks and connected beds; supports guarded repair scans and cleanup for missing registrations.
- **Environmental recovery:** Warns about gravity-affected sign supports and reconciles registrations if environmental events destroy signs, with readable audit logs and bounded retries.

- **Mark & Mantle integration (1.0.8):** An optional bounding-box API lets Mark & Mantle check for registered WayBridge signs before changing protected structures. WayBridge also refuses new sign registrations overlapping protected Mark & Mantle infrastructure when that plugin is installed.

## Installation

1. Download or build the WayBridge JAR.
2. Stop the Paper server; place the JAR in `plugins/`.
3. Start the server. WayBridge creates `plugins/WayBridge/config.yml` and its SQLite data file (`plugins/WayBridge/data.db`).
4. Optionally configure settings, then restart as appropriate.

To build from source, install JDK 25 and Maven. Run `mvn install` in the Superintendent 0.1.0-dev.2 project first to make its integration API available, then build WayBridge.

```bash
mvn clean package
```

Install the WayBridge JAR produced in `target/`. WorldGuard, Mark & Mantle and Superintendent are optional server plugins.

With Superintendent travel preparation enabled, an authorized trip can begin loading its existing destination chunks in the final second of the countdown. Trips still recheck the signs, access and landing area at departure. Paper can unload prepared chunks normally. The standard trip loader also handles declined preparation, cancellations followed by a new trip, and arrivals after a chunk has unloaded.

## Create a WarpTarget

Place a sign with (use `[WPT]` on compact hanging signs):

```text
[WarpTarget]
Home


```

- Line 1: `[WarpTarget]` or `[WPT]` (case-insensitive)
- Line 2: globally unique name (1–16 characters; letters, digits, spaces, `_`, `-`)
- Line 3: optionally `Private` (case-insensitive); otherwise the target is public
- Line 4: leave empty; WayBridge fills it automatically

To connect another sign, place (or use `[WP]` instead):

```text
[Warp]
Home


```

Right-click a registered `[Warp]` or `[WP]` sign to travel. For a **public** target, line 4 displays the destination world name; for a **private** target it displays `Private`. Missing links show `Target missing`. WayBridge fills sign owner and status details automatically. WarpTarget signs show the linked-sign count.

A destination must exist before a connecting Warp sign can be registered. Destinations on separate Paper worlds are supported; separate proxy backend servers are not.

### Nether roof restriction (1.0.7)

WayBridge does **not** facilitate travel onto the Nether roof. In worlds whose Bukkit environment is `NETHER`, WayBridge rejects new WarpTargets at **Y=128 or higher**. The safe-arrival search excludes all candidates whose *feet* would be at or above Y=128, regardless of whether the WarpTarget itself is below the ceiling. The restriction is rechecked immediately before asynchronous teleportation, and applies to administrators/operators as well.

Existing above-roof WarpTargets remain stored for administrator inspection but cannot be used as teleport destinations. This check is independent of the world name, sign privacy, and the usual collision/hazard checks. It does not alter vanilla mechanics or prevent movement by other methods.

## Privacy, invitations and ownership

All WarpTargets are **public by default**. Create one as private with `Private` on line 3, or run `/waybridge private` and left-click an existing target within 30 seconds. `/waybridge public` reverses this.

```text
/waybridge invite Home PlayerName
/waybridge uninvite Home PlayerName
/waybridge invites Home
```

Invited players may use the target and create connecting Warp signs. Each sign retains its creator's ownership; the target owner and authorized administrators can also manage linked signs. Revoking an invitation removes destination access immediately but does not silently delete existing signs. Player names must already be available in the server's player-profile cache for invitations.

Existing links inherit privacy dynamically. Sign text for unloaded chunks is reconciled when those chunks load. Privacy authorization is checked against current registration data, independently of visual refresh timing.

## Commands

| Command | Purpose |
| --- | --- |
| `/waybridge` or `/waybridge help [page]` | Interactive help |
| `/waybridge list` | List registered WarpTargets |
| `/waybridge inspect` | Inspect the sign you're looking at |
| `/waybridge private` | Make a selected WarpTarget private (left-click) |
| `/waybridge public` | Make a selected WarpTarget public (left-click) |
| `/waybridge invite <target> <player>` | Grant access |
| `/waybridge uninvite <target> <player>` | Revoke access |
| `/waybridge invites <target>` | List target invitees |
| `/waybridge relink` | Select an orphaned Warp sign and reconnect it, subject to ownership checks |
| `/waybridge reservation info <name>` | Inspect a reserved name and its owner (admin) |
| `/waybridge reservation clear <name>` | Preview and confirm removal of an inactive reservation (admin) |
| `/waybridge reload` | Reload configuration (admin) |
| `/waybridge migrate` | Guided SignWarpX migration (admin) |
| `/waybridge migrate rollback` | Guided migration rollback for eligible sessions (admin) |

Tab completion is permission-aware and suggests relevant target names and player names when authorized. The `list` command currently lists all registered targets and their coordinates; **private** means access-controlled, not hidden from the server-wide target listing.

## Permissions

| Permission | Default | Purpose |
| --- | --- | --- |
| `waybridge.create.target` | Everyone | Create WarpTargets |
| `waybridge.create.warp` | Everyone | Create connecting Warp signs |
| `waybridge.use` | Everyone | Use Warp signs |
| `waybridge.admin` | OP | Administration and overrides |

WayBridge checks ownership and private invitation rules in addition to these permissions. When `respect-worldguard: true`, WorldGuard checks are applied where integrated.


### Sign integrity and repair (administrators)

Registered signs are protected against direct removal and against breaking their supporting blocks. This also covers both halves of a bed when a registered sign is attached to either half, and the floor supporting that bed. Remove the sign itself first so normal ownership checks and deregistration can run. Explosions and pistons are also prevented from removing protected blocks where possible. External world editors and plugins may still remove signs without normal block events.

Use the guided, conservative repair commands:

```text
/waybridge repair scan
/waybridge repair list
/waybridge repair cleanup
```

`scan` checks only registrations in **already-loaded chunks**; it never loads extra chunks. It separates physically missing signs, registered-sign conflicts, and unloaded or unavailable positions. `list` displays up to 25 missing/conflicting registrations. `cleanup` previews missing registrations and provides a clickable confirmation (60-second expiry). Confirming rechecks each entry, creates a SQLite backup under `plugins/WayBridge/repair-backups/`, then removes still-missing registrations. Conflicts and unloaded chunks are never deleted. The cleanup operation does not alter any world blocks.

Always back up worlds and plugin data before running cleanup. This is a targeted SQLite integrity repair, not a substitute for normal backups.

## Configuration

The default `plugins/WayBridge/config.yml` covers:

- Warp name length and teleport cooldown
- Countdown duration, title/actionbar display, movement/damage cancellation, and click sounds
- Teleportation, registration, and failure effects
- WorldGuard build protection
- SignWarpX database path and scan limits
- Rate limits for chunk lookup and sign refresh
- Optional performance diagnostics

Example:

```yaml
teleport:
  countdown:
    enabled: true
    seconds: 5
performance:
  chunk-lookups-per-tick: 1
  sign-refreshes-per-tick: 4
  max-pending-signs: 4096
  diagnostics: false
```

With diagnostics enabled and the server restarted, aggregate performance data is written to `logs/WayBridge/diagnostics-0.log`, with rotating backups. Warnings and errors remain in Paper's standard `logs/latest.log`.

## SignWarpX migration and rollback

Run `/waybridge migrate` as an administrator to launch the guided wizard: choose SignWarpX, select a chunk-scan strategy, review results, and explicitly authorize conversion. The source SignWarpX SQLite database is read-only to WayBridge; conversion updates WayBridge registrations and physical sign text. **Disable SignWarpX before applying a migration.**

Before migrating, **back up both your world files and `plugins/WayBridge/`**. Scans can use loaded chunks or an administrator-approved full-world scan; migration journals and database snapshots help recovery.

`/waybridge migrate rollback` provides a guided rollback for migration sessions that generated the required final-state manifest. Older sessions may require manual recovery. New migrations reacquire existing candidate chunks as needed. A durable journal records each registration identity and both sign faces. On restart WayBridge resumes interrupted imports and confirmed rollbacks after checking the recorded state. An administrator can retry a paused session with `/waybridge migrate recover <backup-id>` after resolving the reported conflict. Legacy rollback manifests require loaded chunks and can require manual recovery when an older interruption left insufficient evidence. Never attempt a rollback without a separate world and database backup.

## Integration API

WayBridge's main plugin class provides:

```java
public boolean isRegisteredSign(org.bukkit.block.Block block)
```

Use it on the enabled WayBridge plugin instance, on the main server thread. It recognizes registered target and connecting signs, including orphaned Warp signs. This supports external sign-edit protection such as VanillaPlusSuite.

## Notes

- WarpTarget names are case-insensitive and globally unique.
- Destroying a WarpTarget can leave orphaned Warp signs. Their old identity is not reassigned automatically to a replacement with the same name; an authorized user can relink them.
- WayBridge cannot intercept every direct sign change made by arbitrary third-party plugins or NMS modifications.
- **First public release:** version 1.0.0 is based on the previously tested internal 1.0.29 codebase; only publication metadata and documentation have changed.

### Migration scan progress (1.0.2)

During an active full-world migration scan, WayBridge automatically restores the progress boss bar when the **administrator who started the scan** reconnects (after approximately one second). Other administrators can still inspect the scan with `/waybridge migrate status`, but do not inherit the owner's boss bar.

Progress is logged to Paper's `logs/latest.log` every 60 seconds by default, plus start, completion, and cancellation messages. Configure `migration.scan.console-progress-interval-seconds` (set to `0` to suppress periodic messages). Regular operational events continue to appear in Paper's usual log rather than `logs/WayBridge/` performance diagnostics.

**Do not restart Paper during a scan:** scan progress is in-memory and is not resumable after restart. Install updates only after the scan completes.

## Compact sign headers

WayBridge accepts `[WPT]` as a short alternative to `[WarpTarget]` and `[WP]` as a short alternative to `[Warp]` (case-insensitive). Both formats have identical functionality, ownership, privacy, and relinking rules. WayBridge preserves the chosen header during display refreshes, making the aliases especially useful on hanging signs. Existing full-length signs remain unchanged.

**Legacy migration note:** SignWarpX used the same short headers. Existing WayBridge registrations take precedence during legacy scans; however, an **unregistered** short-header sign may be ambiguous, so review migration previews before applying them.

## Reserved names and legacy sign aliases

WarpTarget names remain reserved while orphaned Warp signs may reference the original owner. Administrators can inspect a claim using `/waybridge reservation info <name>` and can clear an inactive claim with `/waybridge reservation clear <name>`. A clickable confirmation expires after 30 seconds. Active WarpTarget reservations cannot be cleared. Clearing does not delete, transfer, or automatically reconnect orphaned Warp signs. Administrative clears are written to the server log.

`[WP]` and `[WPT]` are valid native WayBridge headers, as are `[Warp]` and `[WarpTarget]`. Legacy SignWarpX detection no longer treats short headers alone as proof of origin; a recognized source signature or independently matched destination position is required. Ambiguous legacy signs may require manual review.

### Safe arrival search

WayBridge searches nearby positions, including lower elevations below hanging WarpTargets, for safe standing space. Set `teleport.safe-arrival.horizontal-radius` (default 5, maximum 8) and `teleport.safe-arrival.vertical-radius` (default 8, maximum 16) in `config.yml`. The plugin asynchronously loads the nearby candidate chunks, then checks the destination on the main server thread. Teleportation fails when no safe position is found.

Website: https://help.iruixos.com

### Safe-arrival safety rules

The arrival search stays bounded by `teleport.safe-arrival.horizontal-radius` and `vertical-radius`. It requires a 2×2 footprint, dry collision-free headroom, full-height standing surfaces and a valid world-border position. WayBridge checks unloaded chunks asynchronously. Paper may need to upgrade saved 26.3 terrain on its first visit. Only a chunk reported as `OUTDATED` gets upgrade permission. Chunks reported as `PARTIAL` or `NOT_GENERATED` are skipped. The search uses no force-load tickets and never requests generation as a fallback for a failed read.

If the sign was valid before the server upgrade, leave its registration in place. An unavailable destination gets one bounded recheck. If it still fails, check the console for the destination world ID and chunk coordinates. Load failures and unsafe landings produce different player messages. A console warning for unavailable terrain is limited to one per 30 seconds.


### Temporary and explosive sign supports (1.0.6)

WayBridge refuses to register `[WarpTarget]`/`[WPT]` and `[Warp]`/`[WP]` signs attached directly to **straw beds** or **TNT**. Straw beds vanish when used; TNT can be destroyed by ignition/explosion. Either could remove a sign without its ordinary deregistration event. Registration is checked after the sign editor closes, before any database write; rejected signs are removed and their vanilla drops returned. Place Warp signs on permanent supporting blocks instead. Existing ordinary-bed protection remains unchanged.


## Gravity-supported sign integrity

WayBridge permits sign registration when the attached supporting block is affected by gravity, and warns the sign creator that a fall may destroy the sign. Normal player attempts to break sign supports remain protected. Falling-block and selected environmental block-change events schedule a conservative verification of the physical sign. When a sign has actually disappeared and its registration identity is unchanged, WayBridge deregisters it and updates its linked WarpTarget. Signs that have been replaced or otherwise conflict with the database remain for administrator inspection using `/waybridge repair`. No background world or chunk loading occurs during this verification.

### Environmental destruction audit log

When an environmental event destroys a registered WayBridge sign, the server console and `logs/latest.log` record the warp name, sign creator (cached profile name when available), world name, block coordinates, and reason. If the creator name cannot be resolved, `Unknown player` is shown.


### Sign reconciliation (1.0.6)

Environmental reconciliation retries transient SQLite cleanup failures up to three times (20, 40, and 80 ticks between attempts). If all retries fail, WayBridge preserves the registration and logs a warning to run `/waybridge repair scan`. This does not change how unobserved missing signs are handled.


Environmental sign-loss checks now use `SignReconciliationService`, a centralized main-thread coordinator. It deduplicates delayed checks, validates the original registration and target identity before deletion, and defers a witnessed destruction check if a chunk unloads before verification. Pending checks resume when that chunk next loads.

Normal chunk-load synchronization also inspects registered locations for missing signs; these *unwitnessed* discrepancies are only logged for administrator review, not automatically deleted. `/waybridge repair scan`, `list`, and confirmed `cleanup` reuse the same classification and identity-checked cleanup operation. Pending tasks are in memory and do not survive a server restart; the repair commands remain the recovery path for those cases.

## Mark & Mantle interoperability (1.0.8)

WayBridge exposes `hasRegisteredSigns(org.bukkit.World, org.bukkit.util.BoundingBox)` on its plugin instance. It returns `true` when a registered WayBridge sign overlaps the supplied volume (expanded by one block on each side per sign), letting Mark & Mantle conservatively avoid destructive structure changes. It fails closed (`true`) if called off the server thread or if the database is unavailable.

When Mark & Mantle is installed and enabled, WayBridge checks for protected Mark & Mantle blocks in a 3×3×3 area around a newly created sign before registration. If protection is detected, the sign is not registered. The check is fail-closed on integration errors. Existing registrations are unaffected.

## 1.0.9 integration and diagnostics

`isRegisteredSignOrSupport(Block)` checks a registered sign or a physical support before a bulk block edit. Call it on the primary thread. `hasRegisteredSigns(World, BoundingBox)` keeps its one-block placement margin. `/waybridge inspect` reports the physical sign, link identity and access. Authorized players can also check the destination and landing space in chunks that are already loaded. Invite commands accept multiword names, for example `/waybridge invite West Gate Alex`.
