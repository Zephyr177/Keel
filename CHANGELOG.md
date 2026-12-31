# Changelog

## Unreleased

### Added

- Added Paper and Folia server plugin builds (`*-paper.jar`) for supported Paper API releases from 1.20.6 through 26.4.1, with `folia-supported: true`, Folia-compatible global/entity schedulers and `/keel` commands. Vanilla clients connect over ordinary TCP while Keel clients use QUIC or Keel TCP.
- Added CI builds, release target selection and Paper/Folia smoke tests for the plugin targets.

### Fixed

- Fixed Keel TCP encryption ordering on clients when a server (such as Paper) applies encryption before or after the Keel TCP switch, keeping Minecraft ciphers outside Keel framing.

- Fixed QUIC logins hanging or disconnecting with Krypton, Krypton Reno and Krypton FNP, including Minecraft 26.4's separate encryption keys for each direction.
- Fixed `VarInt too big` disconnects while loading terrain with Krypton and its Forge and NeoForge ports. Keel clients now read sync packets from 2 MiB through 8 MiB when Packet Fixer or Krypton's own encoder writes a four-byte length.
- On NeoForge 1.21.1, Keel now negotiates TCP compression before Forgified Fabric API enables vanilla compression. When Sable uses the game's UDP port, Keel skips QUIC probes and can still compress traffic over TCP.

## 0.1.0 — 2026-12-30

Initial release for Minecraft 1.7.10, 1.12.2 and 1.16.5 through 26.4.1.

- Connect over QUIC or Keel TCP with streaming Zstd compression. QUIC can resume a session after a short outage.
- Reuse cached terrain across visits and load nearby chunks first. Keel also compresses entity movement, block entity updates and mod data.
- Check connection and traffic statistics with F3, F3 + K and the `/keel` commands.

See [version support](docs/support.md) for the 98 Fabric, Forge and NeoForge builds, Java requirements and test coverage.

### Known issues

- Fabric 1.20.1 occasionally timed out before the TCP upgrade in loopback tests.
- NeoForge 47.1.106 required disabling the FML early loading window in the HUD test environment.
