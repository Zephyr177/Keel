# Cross-platform release jars

The mod loads one native library from `natives/keel/` using the
architecture of the running JVM. No native is downloaded at game startup.
`/keel status` reports the classifier and whether the library loaded.
Vanilla TCP remains available if a library is absent or cannot load.

## Packaging and startup

`:native:packNatives` groups the staged binaries by CPU in `natives/keel/<cpu>.xz`.
Sharing an 8 MiB LZMA2 dictionary across related binaries saves space compared
with independent ZIP entries. The x86_64 and ARM64 groups also use BCJ filters.
The jar includes a private copy of XZ for Java; no system XZ executable is needed.
This affects distribution only, not network compression or the wire protocol.

`index.properties` maps each classifier to its uncompressed byte offset, size
and SHA-256. On a cold start the loader streams past any earlier entries in
the CPU group, writes only the requested library to a temporary file and
checks its digest before atomic installation. Entries later in the group
cost more CPU on first use. A matching cached file skips XZ entirely, even
across releases that contain the same native binary.

## Runtime requirements

Each Minecraft version and loader combination has one release jar with all 12 targets:

| Classifiers | Build target |
|---|---|
| `macos-aarch64`, `macos-x86_64` | macOS ARM64 and Intel JVMs (including Rosetta) |
| `windows-x86_64`, `windows-aarch64` | MinGW-w64 x64 and LLVM-MinGW ARM64 UCRT |
| `linux-x86_64`, `linux-aarch64` | glibc 2.17+ |
| `linux-x86_64-musl`, `linux-aarch64-musl` | dynamically linked musl |
| `linux-riscv64`, `linux-loongarch64` | RV64GC glibc 2.27+, LoongArch64 glibc 2.36+ |
| `android-aarch64` | Android API 24, 16 KiB ELF load alignment |
| `freebsd-x86_64` | FreeBSD 14.4 amd64 sysroot |

On Linux, the loader checks the JVM's mapped libraries, falling back to
Alpine detection when procfs is unavailable. For nonstandard launchers use
`-Dkeel.libc=gnu`, `-Dkeel.libc=musl` or `-Dkeel.libc=bionic` to select the
actual JVM ABI. Android uses `java.io.tmpdir` rather than the game directory
because shared storage often disallows executable mappings. A Java Edition
launcher must supply a writable, executable private directory and allow JNI.
This does not add Bedrock support or bypass Android platform restrictions.

The JNI binaries do not supply Java, Fabric, LWJGL or graphics drivers.
The 1.7.10, 1.12.2 and 1.16.5 builds target Java 8. Minecraft 1.20.1–1.20.4 needs
Java 17, 1.20.5–1.21.11 needs Java 21 and 26.1–26.4.1 needs Java 25. All targets require
a 64-bit JVM. Native tests on macOS ARM64 and Rosetta x86_64 are not device
tests on other systems.

## Building the native libraries

The [Cross-platform jars workflow](../.github/workflows/bundles.yml) builds
each library on the cheapest suitable runner and then merges them:

- An Ubuntu runner cross-compiles both `macos-aarch64` and `macos-x86_64` with
  Zig 0.17.1 and a `zig cc` wrapper for C dependencies. This avoids the macOS
  hosted runner queue completely.
- Ubuntu x64/ARM64 runners build the Linux, Android and FreeBSD targets with
  Zig 0.17.1, `cargo-zigbuild` 0.25.1, Android NDK r27d, LLVM-Mingw and the FreeBSD
  14.4 amd64 sysroot.
- The Windows x64 runner builds its own DLL with MinGW-w64. Windows ARM64 is
  cross-compiled on Ubuntu with LLVM-Mingw UCRT to avoid the slow Windows
  ARM64 runner.
- A single Ubuntu job collects all 12 staged libraries into
  `native/prebuilt/<classifier>/` and builds the distribution jars with
  `-Pkeel.natives=none`, so no Rust toolchain is needed for packaging.

The workflow contains the exact Rust target list, download URLs and SHA-256
checks. To build only specific classifiers locally (or in CI), pass
`-Pkeel.native` as a comma-separated list to `:native:stageNatives`:

```sh
./gradlew :native:stageNatives -Pkeel.native=macos-aarch64,macos-x86_64
```

A full local release build on macOS can still compile all 12 targets in one
pass. Use the same toolchain layout, with absolute paths without spaces:

1. Install Rust stable with the listed targets, Xcode command line tools,
   Zig 0.17.1, `cargo-zigbuild` 0.25.1 and MinGW-w64. Set `LLVM_MINGW_HOME` to
   the extracted LLVM-MinGW UCRT distribution for ARM64 Windows.
2. Set `ANDROID_NDK_HOME` to Android NDK r27d.
3. Set `FREEBSD_SYSROOTS` to the parent of `freebsd-amd64/`. Extract `lib`,
   `usr/lib` and `usr/include` from the amd64 `base.txz` into that directory.
   Set `LLVM_BIN` to the directory with `llvm-ar` and
   `ld.lld` (the NDK's `toolchains/llvm/prebuilt/darwin-x86_64/bin` works).

```sh
./gradlew build collectModJars -Pkeel.natives=release
```

For a [scoped release](releasing.md#choose-the-release-scope), resolve the
committed selection first. Use the same version in both commands. A plain
unqualified `build` task would also schedule unselected Minecraft projects.

```sh
version=0.1.0-alpha.1
./gradlew --configure-on-demand :releaseTargets
python3 -B .github/release/scope.py --version "$version"
targets=$(paste -sd, build/release/selected.txt)
./gradlew --configure-on-demand :build :java:core:build :java:netty:build :collectModJars \
  -Pkeel.natives=release "-Pmod.version=$version" "-Pkeel.targets=$targets"
```

The finished jars are copied to `build/bundles/`. Plain `./gradlew build`
uses only the host library for development and does not replace those jars.
`-Pkeel.natives=none` skips Cargo and requires all 12 prebuilt libraries under
`native/prebuilt/<classifier>/`.

`NativeLibraryTest` checks platform aliases, libc detection, cache repair
and extraction of every selected binary including its machine type.
To test an actual packaged jar on a matching JDK, run
`java -cp <path-to-jar> .github/BundleSmoke.java`. It loads JNI, binds a
loopback QUIC endpoint and round-trips data through a pair of zstd sessions.
