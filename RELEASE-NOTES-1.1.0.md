# WayBridge 1.1.0

![WayBridge 1.1.0 Release](https://raw.githubusercontent.com/iruixos/WayBridge/bb705c202c23da2f38c6da06d04c57e974312626/assets/releases/waybridge-1.1.0.png)

For Minecraft Java Edition 26.4.1 on Paper 26.4.1 with Java 25. Tested on build 88 beta. Install `waybridge-1.1.0.jar` on the server. Players can join with a vanilla client.

## Travel and signs

- Warp signs can reach unloaded destinations saved on 26.3. WayBridge asks Paper to upgrade existing outdated terrain and skips missing or partial chunks.
- Travel checks the original route, current access, both physical signs and landing space before moving a player. A redirected or cancelled trip does not start the cooldown.
- The safe arrival search checks player width at the world border, full-height footing and a two-by-two landing area. The Nether roof restriction remains in force.
- Registration checks the completed edit and both faces before issuing a refund. Wall-hanging signs check both supports for TNT.
- Changing a target updates connected signs in batches. Empty chunks skip registration lookups, and populated chunks reuse the in-memory sign index.

## Ownership and recovery

- Private targets keep their access rules during upgrades and restarts. Missing or inconsistent privacy data stops activation with a console message.
- Replacing a destination leaves old Warp signs disconnected until an authorized player explicitly relinks them. A different owner cannot inherit the links.
- SignWarpX discovery checks creator identities, privacy flags and ambiguous names. Conversion rechecks the source and both sign faces. Journal recovery and rollback stop on conflicting edits.
- Invalid configuration reloads keep the active settings. A malformed configuration at startup prevents activation.

## Updating from 1.0.11 or a development build

1. Stop the server. Back up all worlds, the old JARs and the entire `plugins/WayBridge/` folder together.
2. Replace only the WayBridge JAR. Keep the database, settings, migration journals and backups. No SignWarpX migration is required for an existing WayBridge installation.
3. Start Paper and check the version and registration counts. Test a public route, a private route and a destination in an unloaded world area. Expect `/waybridge list` to show coordinates for all targets, including private ones.

Superintendent, WorldGuard, Mark & Mantle and VanillaPlusSuite are optional. Check the [configuration](src/main/resources/config.yml) and [installation and recovery guide](README.md#installation-and-updating) before upgrading.
