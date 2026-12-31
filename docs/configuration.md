# Configuration and troubleshooting

[Installation](../README.md#installation) · [Diagnostics](measurement.md) · [Native platforms](native-bundles.md#runtime-requirements)

Keel creates `config/keel.properties` on first launch (`plugins/Keel/keel.properties` for the Paper/Folia plugin). Each client and server has its
own file. Edit the existing keys, save and restart the affected game or server.
The defaults work for a direct connection with TCP and UDP on the game port.

**Java 8 builds:** New configurations use the same `compression.level=3` and
`compression.windowLog=22` (4 MiB) defaults as modern builds. Existing explicit values are preserved.
On Forge 1.7.10 and 1.12.2, both peers need `tcp.enabled=true` for
streaming Zstd over TCP. Terrain caching is independent. Missing registration
markers or incompatible windows leave vanilla TCP active.
On 1.7.10, `connect.tcpDelayMillis`
ends a pending QUIC attempt before starting TCP. Check `chunkCache.enabled=true`
and `compression.play=true` if upgrading from a transport-only test build.
See [Java 8 diagnostics](measurement.md#java-8-builds).

## Common setups

| Goal | Settings |
|---|---|
| Use only TCP on a host without UDP | Set `quic.enabled=false`. Leave `tcp.enabled=true` on both sides to allow Keel TCP. |
| Put QUIC on a separate port | Set e.g. `quic.port=25566` on both sides. Allow and forward UDP 25566. Players still join the usual Minecraft address and TCP port. |
| Use Sable on NeoForge 1.21.1 | With Sable's UDP pipeline active on the game port, Keel skips QUIC probes and negotiates Keel TCP. To use both UDP transports, set a separate `quic.port` on both sides. |
| Use Simple Voice Chat on a LAN world | Leave `quic.port=0`. On modern builds, when QUIC owns the LAN port, Keel keeps the existing voice socket open. Simple Voice Chat tells joining clients which UDP port to use. |
| Use a proxy that parses Minecraft packets | Unless the proxy explicitly supports Keel, set `quic.enabled=false` and `tcp.enabled=false` to use vanilla TCP. |
| Keep caching in memory only | On the client set `chunkCache.persistent=false` and leave `payloadCache.channels=` empty. |
| Reduce per-connection memory | Disable `chunkCache.retention` to lower the terrain dictionary limit, or `chunkCache.enabled` to turn it off. `quic.resumeGraceSeconds=0` also removes local replay storage and disables recovery. |

On a LAN host, `/keel status` shows the separate voice port if Keel prevented
a port conflict. Allow that UDP port through the host firewall if needed.
The port can change when reopening a world. Dedicated servers and hosts using
a different QUIC port keep Simple Voice Chat's usual port selection. For
voice chat versions without the LAN hook, use a separate QUIC port on both sides.

### Krypton compatibility

On encrypted QUIC connections, Keel applies Minecraft's login ciphers to the
compressed stream once, including when Krypton handles login on both peers.
TCP connections keep Krypton's encryption handlers. No configuration change is
needed. On modern servers, `/keel status` reports when the server used the
Krypton or Pluto encryption hook. It also reports skipped TCP upgrades when
compression was already active or the expected framing handlers were missing.

On Minecraft 1.16.5 and later, Keel clients handle four-byte packet lengths with
Krypton, Krypton Reno, Krypton FNP or Pluto when Packet Fixer is installed or
Krypton's variable-length encoder is active. This covers sync packets from 2 MiB
through 8 MiB on QUIC and Keel TCP. Vanilla connections and packets sent to the
server keep their existing length checks.

## Connection settings

| Key | Default | Effect |
|---|---|---|
| `quic.enabled` | `true` | Listen for QUIC on the server or attempt it on the client. |
| `quic.port` | `0` | Follow the TCP port number, or specify a UDP port from 1 to 65535. |
| `tcp.enabled` | `true` | Negotiate Keel TCP during login. Disabling it leaves the vanilla TCP listener open. |
| `connect.tcpDelayMillis` | `250` | Client head start for QUIC, 0–30000 ms. Zero starts both together. An early QUIC failure starts TCP immediately. |
| `connect.quicTimeoutMillis` | `1500` | Client deadline for QUIC plus Keel negotiation, 100–30000 ms. |
| `quic.congestion` | `bbr` | Outgoing congestion controller: `bbr`, `cubic` or `newreno`. |
| `quic.resumeGraceSeconds` | `15` | Local recovery deadline after a QUIC timeout or reset, 0–15 seconds. |

The normal QUIC idle timeout is 8 seconds. Recovery needs both endpoints to retain
the session and can replay up to 2 MiB per direction. Game timeouts and queue limits
still apply. The active connection can migrate within one IP family. See
[session recovery](architecture.md#session-recovery) for limits.

## Compression and terrain

Both endpoints negotiate compression features when connecting. Keep defaults until
you have [measured a representative session](measurement.md#checking-the-hud-estimate).

| Key | Default | Effect |
|---|---|---|
| `compression.level` | `3` | Outgoing Zstd level, −7 to 19. Higher levels generally cost more CPU. |
| `compression.windowLog` | `22` | Outgoing Zstd history window as a power of two in bytes, 10–27. Defaults to 4 MiB on all targets. |
| `compression.maxPeerWindowLog` | `24` | Largest peer window accepted, 10–27. Default 16 MiB. A larger requested window prevents negotiation. |
| `compression.play` | `true` | Lossless entity movement, rotation, velocity, teleport, standalone light, repeated mod channel headers and sparse block entity or custom payload updates. |
| `compression.adaptive` | `false` | Allow Zstd level 6 on selected bandwidth-limited QUIC terrain batches. Requires both peers to opt in, chunk caching, server level 3 and a bandwidth signal. Uses extra CPU and memory. |
| `chunkCache.enabled` | `true` | Reuse terrain and light data on Keel connections. Disabling it also disables dependent terrain features. |
| `chunkCache.retention` | `true` | Allow compact revisit records and up to 10 MiB of session dictionary payload per side per connection. Otherwise the limit is 8 MiB. |
| `chunkCache.delta` | `true` | Server: send sparse edits against known ranges. Each listener shares up to 32 MiB of terrain and light history across connections. |
| `chunkCache.heightmaps` | `true` | Predict nearby heights before compression and restore the original values on receipt. |
| `chunkCache.persistent` | `true` | Client: store terrain and light between visits and offer matching content IDs. |
| `chunkCache.regionalOffers` | `true` | Allow up to four terrain offers as the player travels, sharing one limit of 2,048 IDs. |

These limits count cached payload. They exclude metadata, compression workspaces,
buffers and other game memory. Chunk unloading and simulation follow Minecraft's rules.

## Server chunk scheduling

On 1.7.10, `chunks.prioritize` orders the player's pending bulk list. On 1.12.2
it ranks the shared load and send queues. On 1.16.5 and 1.20.1 it orders newly
tracked positions within the same server call. These versions lack chunk batch
acknowledgements, so batch pacing and flight deferral require a newer target.
Builds through 1.20.1 can use `compression.adaptive` with server level 3 by sampling QUIC
queue depth and RTT. Interaction awareness suspends this extra work after player
actions.

| Key | Default | Effect |
|---|---|---|
| `chunks.prioritize` | `true` | Rank and pace pending chunks for QUIC and Keel TCP. Turning it off disables the policies below. |
| `chunks.flightDeferral` | `true` | During steady flight, defer distant chunks about to leave the view behind the player for up to 10 ticks. |
| `chunks.interactionAware` | `true` | Reduce terrain bursts after attacks, block actions, item use and container clicks. |
| `chunks.interactionHoldMillis` | `500` | How long this policy stays active after an interaction, 50–3000 ms. |
| `chunks.targetQueueMillis` | `40` | Soft queue target for terrain during interaction, 10–200 ms. Actual latency depends on the path and server load. |

## Storage and privacy

**Terrain.** The client keeps up to eight snapshots in `.keel/terrain/`, each containing
up to 16 MiB of terrain and light data. Snapshots are scoped by server, player,
protocol and dimension. Coarse positions stay local. The client can send up to
32 KiB of identifiers per session, which may reveal areas it has visited.
Disable `chunkCache.persistent` to stop reading, writing and advertising terrain snapshots.

**Public mod data.** `payloadCache.channels` is empty by default. Only enable it for
channels you have verified carry public, identical data for all players. With
`compression.play=true`, list the same trusted IDs on both ends, for example:

```properties
payloadCache.channels=example:public_recipes,example:public_tags
```

Keel accepts up to 64 channel IDs. For 1.7.10 and 1.12.2, prefix the exact,
case-sensitive channel name with `legacy:` (for example, `legacy:PublicRecipes`).
Leave handshake and multiplexed channels such as `FML|HS` off the list.
The client may store up to 512 KiB of block data
per snapshot in `.keel/terrain/public/` and sends content IDs to the server. Never
include credentials, personal data, player-specific channels or multiplexed channels
such as `neoforge:split`. Clear the list to opt out independently of terrain storage.
To remove both kinds of snapshot, close the game and delete `.keel/terrain/`.

**Packet recordings.** `trace.enabled=false` keeps automatic recording off.
`trace.maxMegabytes=512` limits each file to 512 MiB (range 1–65536).
[Traces](measurement.md#packet-traces) contain private data and live in `keel/traces/`, outside the cache directory.

## Troubleshooting

| Symptom | What to check |
|---|---|
| F3 shows Keel TCP when UDP is open | Run `/keel status` and confirm the bound UDP port. Check host firewall, router and provider rules. TCP may win the connection race even on a working UDP path. |
| F3 shows Vanilla TCP | Verify both JARs and settings. Check `latest.log` on both sides and `native: loaded` in `/keel status`. Confirm [JVM architecture and library requirements](native-bundles.md#runtime-requirements). |
| QUIC appears in logs but gameplay uses TCP | Server-list pings also open connections. Check the logged-in player with `/keel stats`. |
| A NeoForge LAN entry is only visible on the host | With `advertiseDedicatedServerToLan=true`, a server bound to `127.0.0.1` advertises locally. Other bindings use NeoForge's LAN multicast. |
| The HUD is hidden | Close menus, restore the GUI with `F1` if hidden, then press `F3` + `K`. Rebind under Controls → Key Binds. Local single-player worlds have no remote traffic. |
| Terrain arrives late | Check `/keel diagnose` for server tick time, tracking to readiness, queue time and batch acknowledgements. Compare with the client's F3 timings. |

For a bug report, include both loader versions, operating systems, JVMs, active transport
and the relevant log lines. Remove private addresses, names and tokens before sharing.
