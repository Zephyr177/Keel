<div align="center">

<img src="docs/keel-banner-en.webp" width="100%" alt="Keel — Less bandwidth for Minecraft multiplayer">

[**Download Keel**](https://github.com/chaoji233/Keel/releases) · [Installation](#installation) · [Versions](#version-and-protocol-support) · [Benchmarks](#benchmarks) · [FAQ](#faq) · [简体中文](README.zh-CN.md)

</div>

## What Keel does

- **Saves bandwidth.** Keel compresses repeated machine and entity updates across packets and reuses cached terrain when you return.
- **Loads nearby chunks first.** The server prioritizes the terrain around you while keeping your view distance and game rules intact.
- **Recovers from short outages.** On QUIC, Keel tries to restore the same session so you can keep playing without logging in again.

## Benchmarks

### Bandwidth and load time

At an [ATM10 industrial base](docs/benchmarks/README.md#all-the-mods-10), Keel QUIC reduced **combined upload and download traffic by 96.45%** compared with vanilla TCP. Both clients received 84,604 block entity updates over 90 seconds of steady operation.

![ATM10 bidirectional traffic fell from 296.37 to 10.53 KiB/s. At 2 Mbps with cached terrain, 249 chunks loaded in 1.82 instead of 5.31 seconds and P95 ping fell from 1,917 to 184 ms.](docs/benchmarks/highlights.svg)

The loading and ping figures come from a [separate Fabric test](docs/benchmarks/README.md#fabric-1211-simulated-links). At 2 Mbps and 80 ms round-trip time, Keel QUIC loaded 249 chunks in **3.00 s** on a first visit and **1.82 s** on a return visit with cached terrain.

### Packet loss

On the simulated link below, Keel TCP loaded fastest at 0% and 1% loss. Keel QUIC loaded fastest at 3%, 5% and 10% loss. **QUIC had the lowest P95 in-game ping during loading at all five settings.**

![At 3% packet loss, QUIC cut load time by 66.2% and P95 ping by 93.6% versus vanilla TCP. At 10%, both Keel modes finished all five runs and vanilla timed out every time.](docs/benchmarks/netem.svg)

Each mode ran five times per setting without disk reuse. Points show medians of completed runs. All five vanilla runs timed out at 10% loss. [See the test setup and all 75 results](docs/benchmarks/README.md#packet-loss-on-linux).

### Multiplayer performance

When [32 players joined together](docs/benchmarks/multiplayer.md#transport-comparison), Keel QUIC cut traffic from 47.52 to **26.19 MiB** and server CPU time during login and loading by **55.7%**. The last player finished loading 17 ms later than on vanilla. The server used more memory.

## Installation

1. [Download the JAR](https://github.com/chaoji233/Keel/releases) for your Minecraft version and loader, for example `+1.21.1-fabric.jar`. Put the same Keel version in `mods/` on **both client and server**. For LAN play, install it on the host and each guest who wants to use Keel.
2. Keep the Minecraft TCP port open. For QUIC, allow UDP on the same port (usually `25565`) in your firewall and port forwarding rules.
3. Restart both sides and join as usual. Press **F3** in the world. **QUIC** or **Keel TCP** means Keel is active.

### Paper and Folia servers

For Paper or Folia, put a plugin build ending in `-paper.jar` (for example `keel-0.1.0+1.21.1-paper.jar`) in `plugins/` and restart the server. Players on ordinary Minecraft clients without Keel join normally over vanilla TCP. Players with the matching Keel mod in their client `mods/` folder use QUIC and Keel TCP automatically. Folia servers are supported directly (`folia-supported: true`). The plugin's configuration is `plugins/Keel/keel.properties` and `/keel` works from console or with `keel.admin` permission.

## Version and protocol support

Our long-term targets are 1.7.10, 1.12.2 and the releases from 1.16.5 through 26.4.1. The table lists the builds available on the development branch today.

| Minecraft Java Edition | Loaders | 64-bit Java |
|---|---|---:|
| 1.7.10, 1.12.2 | Forge | 8 |
| 1.16.5 | Fabric, Forge | 8 |
| 1.17 | Fabric | 16 |
| 1.17.1 | Fabric, Forge | 16 |
| 1.18–1.20 | Fabric, Forge | 17 |
| 1.20.1–1.20.4 | Fabric, Forge, NeoForge | 17 |
| 1.20.5, 1.21.2 | Fabric, NeoForge | 21 |
| 1.20.6, 1.21–1.21.1, 1.21.3–1.21.11 | Fabric, Forge, NeoForge | 21 |
| 26.1–26.4.1 | Fabric, Forge, NeoForge | 25 |
| 1.20.6–26.4.1 (selected releases) | Paper, Folia (plugin in `plugins/`) | 21 / 25 |

Keel does not translate between Minecraft versions. Check the release notes for published builds. [Build validation](docs/support.md#build-validation) · [Loader requirements](docs/support.md#loader-versions) · [Features by protocol](docs/support.md#transport-features)

## In-game traffic

Press **F3 + K** to toggle the traffic HUD. It shows five-second average rates and session totals. LAN hosts and authorized server operators can also see [server totals](docs/measurement.md#operator-traffic).

<p align="center">
  <img src="docs/benchmarks/atm10-hud.jpg" width="540" alt="ATM10 traffic HUD showing 8.26 KiB/s measured download and 298 KiB/s estimated vanilla download"><br>
  <sub>Screenshot from a separate session. The HUD compares measured traffic with a vanilla estimate.</sub>
</p>

Server operators can run `/keel stats` to check each player's connection and traffic. Start with `/keel diagnose` to investigate slow chunk loading or server stalls.

## FAQ

**Can I use a TCP-only tunnel?** Yes, if it forwards the byte stream unchanged. Keel TCP supports streaming Zstd on all supported versions. [TCP-only settings](docs/configuration.md#common-setups)

**Why does F3 show Vanilla TCP?** The connection is using standard Minecraft networking. Check that both sides have Keel, then run `/keel status` to check the native library and ports. [Troubleshooting](docs/configuration.md#troubleshooting)

**Is my player safe during an outage?** You can still take damage. By default, QUIC tries to restore the session for up to 15 seconds after a timeout or reset. Quitting, kicks and server restarts end the session.

**Does it work on Paper or Folia?** Yes, as a server plugin (`*-paper.jar` in `plugins/`). Plugin clients are not required; vanilla clients connect over ordinary TCP, and Keel clients get QUIC and Keel TCP. On Folia, tasks use Folia's global and entity schedulers.

**Where are the settings?** After the first launch, edit `config/keel.properties` (or `plugins/Keel/keel.properties` on Paper/Folia) and restart that client or server. Keep [`online-mode=true`](docs/protocol.md#security) on public servers. Terrain caching is on by default and clients can send cache identifiers to the server. [Storage and privacy](docs/configuration.md#storage-and-privacy)

## More documentation

- [Configuration](docs/configuration.md) · [Commands and measurements](docs/measurement.md) · [All benchmarks and raw data](docs/benchmarks/README.md)
- [Changelog](CHANGELOG.md) · [Known issues](CHANGELOG.md#known-issues) · [Report a bug](https://github.com/chaoji233/Keel/issues/new/choose) · [Report a security issue privately](SECURITY.md)
- [Build and contribute](CONTRIBUTING.md) · [Architecture](docs/architecture.md) · [Wire protocol](docs/protocol.md) · [Native platforms](docs/native-bundles.md#runtime-requirements) · [MIT license](LICENSE)
