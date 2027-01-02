# WayBridge release history

[Current release · WayBridge 1.1.3](RELEASE-NOTES-1.1.3.md) · [Installation and updating](README.md#installation-and-updating)

The following notes describe earlier builds and their original requirements.

## [WayBridge 1.1.2](RELEASE-NOTES-1.1.2.md)

Detached signatures for manual installations and Courier updates.

## [WayBridge 1.1.1](RELEASE-NOTES-1.1.1.md)

Safer landings near the front of warp signs, including slabs, paths, farmland and signs obscured by trapdoors.

## [WayBridge 1.1.0](RELEASE-NOTES-1.1.0.md)

Paper 26.4.1 support, travel to saved destinations from 26.3, sign protection and recovery improvements.

# WayBridge 1.0.12-dev.3

For Paper 26.4.1 build 88 beta and Java 25. Replace 1.0.12-dev.2 with the new JAR while the server is stopped. Retain the WayBridge folder, registered signs, invitations and settings. Superintendent 0.1.0-dev.2 remains optional.

An unloaded WarpTarget saved on 26.3 could produce “Could not load the destination chunk.” Paper reported the chunk as outdated and returned no result for an existing-only read. WayBridge now checks Paper’s generation state asynchronously, then allows an upgrade only for an `OUTDATED` result. This covers both ordinary departures and optional countdown preparation. The search skips chunks reported as `PARTIAL` or `NOT_GENERATED`. It uses no travel tickets.

Departure rechecks the route, player, permissions, target sign and safe landing. A chunk that drops out between reads can be refreshed without generation. A temporarily incomplete destination gets at most one more pass. Persistent failures produce a rate-limited console warning identifying the world and destination chunk.

All 20 Maven tests passed. Native tests reproduced the failure with 1.0.12-dev.2 and exercised the fix on upgraded 26.3 worlds, including a wall sign using `[WP]` and a `[WPT]` at a four-chunk corner. Tests covered single-player countdowns with and without Superintendent, missing terrain, unsafe landings, permission changes, cancellation, repeat trips, a restart and cross-world travel.

# WayBridge 1.0.12-dev.2

Built with JDK 25 against Paper API `26.4.1.build.88-beta`. The plugin declares `api-version: 26.4.1`. Keep the previous JAR for older servers.

This update continues 1.0.12-dev.1 with Superintendent 0.1.0-dev.2 as an optional runtime integration. Existing sign records, permissions and travel settings carry forward.

All 15 Maven tests passed. On Paper build 88, sign registration, protected supports, Nether destination checks and cross-world travel passed. The native countdown tests covered unauthorized clicks, revoked access, cancellation and fallback. Preparation finished earlier on three permitted routes. Arrival ticks were the same with and without preparation.

# WayBridge 1.0.12-dev.1

Paper 26.4 build 58 and Java 25. This development build adds optional countdown preparation through Superintendent 0.1.0-dev.1. A permit allows an authorized trip to request existing destination chunks during the final second. Concurrent requests for the same chunk share the outstanding read. The ordinary travel path rechecks the destination, permissions and safe landing and can load any chunks still missing at departure.

Install this WayBridge build on the test server to try the travel pilot. The Superintendent server configuration controls admission. WayBridge also runs independently with its normal countdown and departure behavior.

## WayBridge 1.0.11

WayBridge now releases expired travel cooldown entries during its existing sign refresh task. A player who reconnects during a cooldown keeps the remaining time.

Built for Paper 26.3 build 270 and Java 25 with Paper API `26.3.build.270-stable`. Replace the previous JAR and restart Paper. Existing Warp signs, private targets, invitations and migration journals carry forward. The sign and area lookup methods used by companion plugins keep their existing signatures.

## WayBridge 1.0.10

Built for Paper 26.3 build 263 with Java 25. This version identifies the build 263 update to 1.0.9.

## WayBridge 1.0.9

- Bound travel to the physical Warp and WarpTarget chosen at the start of the countdown. Cancelled movement and teleport events now preserve pending travel.
- Added source, destination, access and landing diagnostics to `/waybridge inspect`.
- Preserved private target permissions through interrupted imports. New migration and rollback sessions verify sign text, registration identities and chunk availability as they progress and when they resume.
- Reduced block-event database reads, paged sign refresh work, and indexed link counts and buffered structure checks.
- Added the exact sign/support check `isRegisteredSignOrSupport(Block)` for cooperating plugins and supported multiword target names in invitations.
- Use the SQLite driver included with Paper. The plugin automatically upgrades existing registrations on first startup.

Paper 26.3 and Java 25. Preserve a backup of the existing database and worlds before a migration or rollback.
