# Agent notes

## Build & verify

- Full build + tests: `./gradlew build` (Gradle runs on JDK 25 via
  `gradle/gradle-daemon-jvm.properties`; Stonecutter 0.10 and Loom 1.20 require it).
- Rust: `cd native && cargo test --workspace && cargo clippy --workspace --all-targets && cargo fmt --all --check`.
- JNI smoke tests: `./gradlew :java:core:test` (builds the host native library first).
- Dev server: `./gradlew :platform:modern:1.21.1-fabric:runServer` (needs `run/eula.txt`;
  the task already passes `nogui`). Server console commands are typed into the task's stdin.
- Dev client joining directly: `runClient --args="--quickPlayMultiplayer 127.0.0.1:25565 --username Dev"`
  (needs `online-mode=false` in `run/server.properties`).
- Paper/Folia plugin target build: `./gradlew --configure-on-demand :platform:paper:1.21.1-paper:build`
  (Paper targets live in `platform/paper/versions/<mc>-paper` and share `platform/paper/src`).
- Paper/Folia live smoke test: `python3 -B .github/paper-smoke.py` (needs plugin jars and
  test classes built first; downloads Paper/Folia servers and exercises vanilla TCP,
  Keel TCP and QUIC clients).
- Measurement tooling (`docs/measurement.md`): `keel-netsim` and `keel-trace` binaries in
  `native/crates/keel-tools`.
- The trace format is defined twice: `java/netty/.../TraceWriter.java` and
  `native/crates/keel-tools/src/trace.rs`. `TraceWriterTest` and `tests/trace_fixture.rs`
  share `tests/fixtures/sample.nttrace`; regenerate it with `./gradlew :java:netty:test -PupdateFixtures`.

## Conventions

- Java modules under `java/` target Java 8 (`options.release = 8`) and must not use
  Minecraft classes.
- `QuicStats` field order must match the array written by `quic::stats` in keel-jni.
- Native method signatures live in two places that must match:
  `java/core/.../nativeio/NativeBridge.java` and `native/crates/keel-jni/src/natives/mod.rs`.
- Calls into quinn that spawn tasks (`Endpoint::new`, `connect_with`) must run inside
  `runtime.enter()`; JNI calls arrive on plain Java threads.
- Code comments and docs are in English; README has a zh-CN translation.
