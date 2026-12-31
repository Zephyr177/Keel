<div align="center">

<img src="docs/keel-banner-zh-CN.webp" width="100%" alt="Keel（龙骨）— MC 联机更省流量，弱网也能玩">

[**下载 Keel**](https://github.com/chaoji233/Keel/releases) · [安装](#安装) · [支持版本](#版本与协议支持) · [性能实测](#性能实测) · [常见问题](#常见问题) · [English](README.md)

</div>

## 核心功能

- **节省流量**。Keel 把机器和实体的重复更新放在一起压缩，重访同一区域时复用已缓存的地形。
- **优先加载附近区块**。服务器先发送玩家身边的地形，视距和游戏规则保持不变。
- **短时断线恢复**。使用 QUIC 时，网络短暂中断后，Keel 会尝试恢复原会话，成功后无需重新进服。

## 性能实测

### 流量与加载时间

在 [ATM10 中期工业基地](docs/benchmarks/README.md#all-the-mods-10)，机器稳定运转 90 秒，两次实测都收到了 84,604 次方块实体更新。相比原版 TCP，Keel QUIC 的**双向流量合计减少 96.45%**，其中下行减少 96.45%，上行减少 86.14%。

![ATM10 基地双向流量从 296.37 降至 10.53 KiB/s。2 Mbps 下再次进服，加载 249 个区块从 5.31 秒缩短到 1.82 秒，加载期间 P95 延迟从 1,917 降到 184 毫秒。](docs/benchmarks/highlights.zh-CN.svg)

图中加载和延迟数据来自[另一组 Fabric 测试](docs/benchmarks/README.md#fabric-1211-simulated-links)。在 2 Mbps、往返延迟 80 毫秒的模拟链路上，Keel QUIC 首次加载 249 个区块用时 **3.00 秒**，再次进服复用缓存后用时 **1.82 秒**。

### 丢包实测

在下图的测试中，0% 和 1% 丢包时 Keel TCP 加载最快，3%、5% 和 10% 时 Keel QUIC 加载最快。五档测试里，**QUIC 在加载期间的游戏内 P95 延迟都最低**。

![模拟 3% 丢包时，QUIC 相比原版 TCP 加载耗时减少 66.2%，P95 延迟降低 93.6%。10% 丢包时原版五轮都超时，两种 Keel 连接均完成五轮。](docs/benchmarks/netem.zh-CN.svg)

每档各测五轮，不复用磁盘缓存。图中取完成轮次的中位数。原版在 10% 丢包时全部超时。[查看 75 轮测试记录和方法](docs/benchmarks/README.md#packet-loss-on-linux)

### 多人服务器实测

[32 人同时进服](docs/benchmarks/multiplayer.md#transport-comparison)时，Keel QUIC 将双向流量从 47.52 MiB 降至 **26.19 MiB**，进服阶段服务端累计 CPU 时间减少 **55.7%**。全员加载耗时比原版多 17 毫秒，服务器内存占用有所增加。

## 安装

1. 在[发布页](https://github.com/chaoji233/Keel/releases)按游戏版本和加载器选择 JAR，例如 `+1.21.1-fabric.jar`。**客户端和服务端**的 `mods/` 目录都要装相同版本的 Keel。局域网联机时，房主和想启用优化的访客都要安装。
2. 保留原有 TCP 端口。要使用 QUIC，还需在防火墙和端口映射中放行同端口的 UDP，通常为 `25565`。
3. 重启两端，照常进服。按 **F3** 查看连接方式。显示 **QUIC** 或 **Keel TCP** 就表示优化已生效。

### Paper 与 Folia 服务端

使用 Paper 或 Folia 服务端时，把以 `-paper.jar` 结尾的插件版（例如 `keel-0.1.0+1.21.1-paper.jar`）放进 `plugins/` 并重启服务器即可。未安装 Keel 的原版客户端照常通过原版 TCP 进服；客户端 `mods/` 里装了对应版本 Keel 的玩家会自动使用 QUIC 和 Keel TCP。Folia 服务端直接支持（`folia-supported: true`）。插件配置文件位于 `plugins/Keel/keel.properties`，控制台或有 `keel.admin` 权限的管理员可执行 `/keel` 命令。

## 版本与协议支持

长期适配目标为 1.7.10、1.12.2 和 1.16.5 至 26.4.1 之间的正式版。下表列出开发分支目前已支持的版本。

| Minecraft Java 版 | 加载器 | 64 位 Java |
|---|---|---:|
| 1.7.10、1.12.2 | Forge | 8 |
| 1.16.5 | Fabric、Forge | 8 |
| 1.17 | Fabric | 16 |
| 1.17.1 | Fabric、Forge | 16 |
| 1.18～1.20 | Fabric、Forge | 17 |
| 1.20.1～1.20.4 | Fabric、Forge、NeoForge | 17 |
| 1.20.5、1.21.2 | Fabric、NeoForge | 21 |
| 1.20.6、1.21～1.21.1、1.21.3～1.21.11 | Fabric、Forge、NeoForge | 21 |
| 26.1～26.4.1 | Fabric、Forge、NeoForge | 25 |
| 1.20.6～26.4.1（部分正式版） | Paper、Folia 插件（放入 `plugins/`） | 21 / 25 |

Keel 不支持跨版本联机。已发布版本请以发布说明为准。[验证范围](docs/support.md#build-validation) · [加载器版本要求](docs/support.md#loader-versions) · [各协议支持的功能](docs/support.md#transport-features)

## 游戏内查看流量

按 **F3 + K** 开关流量面板。面板显示最近五秒的平均速率和本次连接的累计流量。局域网房主和有权限的服务器管理员还能查看[全服统计](docs/measurement.md#operator-traffic)。

<p align="center">
  <img src="docs/benchmarks/atm10-hud.jpg" width="540" alt="ATM10 流量面板，实测下行 8.26 KiB/s，原版预估 298 KiB/s"><br>
  <sub>截图来自另一次联机。面板中的节省率以原版流量估算值为基准。</sub>
</p>

管理员用 `/keel stats` 查看每位玩家的连接和流量。遇到卡顿时，先用 `/keel diagnose` 检查服务器和区块加载情况。

## 常见问题

**只映射 TCP 端口能用 Keel 吗？** 可以，映射服务需要原样转发数据。所有支持版本的 Keel TCP 均可使用 Zstd 流式压缩。[仅用 TCP 的设置](docs/configuration.md#common-setups)

**为什么 F3 显示 Vanilla TCP？** 当前连接使用原版网络。确认两端都装了 Keel，再用 `/keel status` 检查原生库和端口。[排查连接问题](docs/configuration.md#troubleshooting)

**断线后角色安全吗？** QUIC 检测到超时或连接重置后，默认最多尝试恢复 15 秒。角色仍可能受伤。主动退出、被踢或服务器重启会结束会话。

**支持 Paper 或 Folia 吗？** 支持，作为服务端插件安装（`plugins/` 放入 `*-paper.jar`）。客户端不必安装插件；原版客户端走普通 TCP，Keel 客户端自动走 QUIC 或 Keel TCP。在 Folia 上任务使用全局调度器和实体调度器执行。

**配置文件在哪？** 首次启动后编辑 `config/keel.properties`（Paper/Folia 插件端为 `plugins/Keel/keel.properties`），重启对应端生效。公网服务器请保持 [`online-mode=true`](docs/protocol.md#security)。地形缓存默认开启，客户端可能向服务器发送缓存标识。[缓存与隐私](docs/configuration.md#storage-and-privacy)

## 更多文档

- [配置与故障排查](docs/configuration.md) · [命令与测量](docs/measurement.md) · [全部实测与原始数据](docs/benchmarks/README.md)
- [更新日志](CHANGELOG.md) · [已知问题](CHANGELOG.md#known-issues) · [反馈问题](https://github.com/chaoji233/Keel/issues/new/choose) · [私下报告安全问题](SECURITY.md)
- [构建与贡献](CONTRIBUTING.md) · [架构](docs/architecture.md) · [传输协议](docs/protocol.md) · [原生库支持](docs/native-bundles.md#runtime-requirements) · [MIT 许可证](LICENSE)
