# WayBridge 1.0.11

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
