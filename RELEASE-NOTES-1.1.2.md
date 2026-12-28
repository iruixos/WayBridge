# WayBridge 1.1.2

![WayBridge 1.1.2 Release](assets/releases/waybridge-1.1.2.png)

**Signed release.** [iruixos Courier](https://github.com/iruixos/Courier) can verify this JAR with WayBridge’s public key before staging it. Gameplay, commands, settings and saved data are unchanged from 1.1.1.

## Installation

For **Paper 26.4.1** on **Java 25**. Back up your server and stop Paper before a manual update. Replace the previous JAR with `waybridge-1.1.2.jar` and keep `waybridge-1.1.2.jar.sig` beside it in `plugins/`. Keep your existing data and configuration. Start Paper and check `/version WayBridge`.

The detached signature covers the exact JAR. The release includes the public key `WayBridge.pem` and `SHA256SUMS`. Keep the public key, source ZIP and checksum file outside the plugin directory.

## Verify the download

Compare the public key’s SHA-256 fingerprint in DER format with a [trusted copy of the WayBridge public key](https://github.com/iruixos/Courier/blob/9c3acd9e72a48994c1e4bde52da1ad06f9e169a1/src/main/resources/com/iruixos/courier/keys/WayBridge.pem). The expected fingerprint is `cf2a8e8693097b876ee1fce3382834881f04f58bd757d4a52bfda503498dd2c2`.

```sh
openssl pkey -pubin -in WayBridge.pem -outform DER | openssl dgst -sha256
openssl pkeyutl -verify -rawin -pubin -inkey WayBridge.pem -sigfile waybridge-1.1.2.jar.sig -in waybridge-1.1.2.jar
```
