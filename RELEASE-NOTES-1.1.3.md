# WayBridge 1.1.3

![WayBridge 1.1.3 Release](assets/releases/waybridge-1.1.3.png)

**Security update for Paper 26.4.1 and Java 25.** Tested on Paper build 88.

## Changes

- A new sign checks its physical supports, including both sides of a wall hanging sign and both halves and floors of a bed. Protected spawn, the world border, WorldGuard and companion reservations apply to the checked blocks.
- New registrations stay clear of Nexora frames, protected VanillaPlusSuite graves and Mark & Mantle sites.
- Explicit `waybridge.admin` denials apply to operators. Migration progress checks the viewer’s current access after reconnecting. Invite suggestions omit players hidden from the sender.
- SQLite backups pass the destination as a bound parameter, including paths containing apostrophes.

Existing routes and reservations stay in place. If a new sign is refused, check the support blocks and installed protection plugins. Private targets still control access to travel. The route list remains public.

## Manual update

1. Stop Paper and back up the worlds, player data, plugin data and current JAR together.
2. Verify `waybridge-1.1.3.jar` and its signature. Replace the previous WayBridge JAR and keep `waybridge-1.1.3.jar.sig` beside the new JAR in `plugins/`. Keep the existing data folder.
3. Restart Paper and check for `WayBridge v1.1.3` in the console. Review any protection or recovery warnings before players join.

## Verify the download

Compare the SHA-256 fingerprint with a [trusted copy of the WayBridge public key](https://github.com/iruixos/Courier/blob/9c3acd9e72a48994c1e4bde52da1ad06f9e169a1/src/main/resources/com/iruixos/courier/keys/WayBridge.pem). The expected fingerprint of the DER key is `cf2a8e8693097b876ee1fce3382834881f04f58bd757d4a52bfda503498dd2c2`. Use OpenSSL 3 for these checks.

```sh
openssl pkey -pubin -in WayBridge.pem -outform DER | openssl dgst -sha256
openssl pkeyutl -verify -rawin -pubin -inkey WayBridge.pem -sigfile waybridge-1.1.3.jar.sig -in waybridge-1.1.3.jar
```
