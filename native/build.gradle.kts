import java.security.MessageDigest
import org.tukaani.xz.*

buildscript {
    repositories { mavenCentral() }
    dependencies { classpath(libs.xz) }
}

// One native library per JVM ABI. The release build cross-compiles on macOS.
val os = System.getProperty("os.name").lowercase()
val hostOs = when {
    os.startsWith("windows") -> "windows"
    os.startsWith("mac") || os == "darwin" -> "macos"
    os == "freebsd" -> "freebsd"
    os == "linux" -> "linux"
    else -> "unsupported"
}
val hostArch = when (val arch = System.getProperty("os.arch").lowercase()) {
    "amd64", "x86_64", "x64" -> "x86_64"
    "aarch64", "arm64" -> "aarch64"
    "riscv64gc" -> "riscv64"
    "loong64" -> "loongarch64"
    else -> arch
}
val hostMusl = hostOs == "linux" && (System.getProperty("keel.libc") == "musl" ||
    (System.getProperty("keel.libc") == null && file("/etc/alpine-release").exists()))
val host = "$hostOs-$hostArch" + if (hostMusl) "-musl" else ""
val mode = providers.gradleProperty("keel.natives").getOrElse("host")
require(mode in setOf("host", "release", "none")) { "Unknown keel.natives: $mode" }

val targets = mapOf(
    "macos-aarch64" to "aarch64-apple-darwin",
    "macos-x86_64" to "x86_64-apple-darwin",
    "windows-x86_64" to "x86_64-pc-windows-gnu",
    "windows-aarch64" to "aarch64-pc-windows-gnullvm",
    "linux-x86_64" to "x86_64-unknown-linux-gnu.2.17",
    "linux-aarch64" to "aarch64-unknown-linux-gnu.2.17",
    "linux-x86_64-musl" to "x86_64-unknown-linux-musl",
    "linux-aarch64-musl" to "aarch64-unknown-linux-musl",
    "linux-riscv64" to "riscv64gc-unknown-linux-gnu.2.27",
    "linux-loongarch64" to "loongarch64-unknown-linux-gnu.2.36",
    "android-aarch64" to "aarch64-linux-android",
    "freebsd-x86_64" to "x86_64-unknown-freebsd",
)
val nativeOnly = providers.gradleProperty("keel.native").orNull?.split(",")?.map(String::trim)?.toSet()
if (nativeOnly != null) {
    require(nativeOnly.isNotEmpty() && nativeOnly.all { it in targets }) {
        "Invalid keel.native: $nativeOnly"
    }
}
val selected = nativeOnly ?: if (mode == "host") setOf(host) else targets.keys

fun library(platform: String) = when (platform.substringBefore('-')) {
    "windows" -> "keel_jni.dll"
    "macos" -> "libkeel_jni.dylib"
    else -> "libkeel_jni.so"
}

fun Exec.cargoInputs() {
    group = "build"
    workingDir = projectDir
    inputs.files(fileTree("crates"), "Cargo.toml", "Cargo.lock", "rust-toolchain.toml")
}

val cargoBuild = tasks.register<Exec>("cargoBuild") {
    cargoInputs()
    description = "Builds the native library for the host platform."
    onlyIf { mode != "none" }
    if (hostMusl) environment("RUSTFLAGS", "-C target-feature=-crt-static")
    commandLine("cargo", "build", "--release", "--locked", "-p", "keel-jni")
    outputs.file("target/release/${library(host)}")
}

val crossBuilds = targets.mapValues { (platform, spec) ->
    val target = spec.substringBefore('.')
    val taskSuffix = platform.replace("x86_64", "x64").split('-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
    tasks.register<Exec>("cargo$taskSuffix") {
        cargoInputs()
        description = "Builds the $platform JNI library."
        inputs.property("target", spec)
        outputs.file("target/$target/release/${library(platform)}")
        val key = target.replace('-', '_')
        val prefix = "CARGO_TARGET_${key.uppercase()}"
        val cpu = target.substringBefore('-')
        val linux = platform.startsWith("linux-")
        commandLine("cargo", if (linux) "zigbuild" else "build", "--release", "--locked", "-p", "keel-jni", "--target", spec)
        if (target.endsWith("-musl")) environment("${prefix}_RUSTFLAGS", "-C target-feature=-crt-static")
        when {
            target.endsWith("-windows-gnu") -> environment("${prefix}_LINKER", "$cpu-w64-mingw32-gcc")
            target.endsWith("-gnullvm") -> {
                val bin = providers.environmentVariable("LLVM_MINGW_HOME").orNull?.let { "$it/bin/" } ?: ""
                val cc = "$bin$cpu-w64-mingw32-clang"
                environment("${prefix}_LINKER", cc)
                environment("CC_$key", cc)
                environment("AR_$key", "${bin}llvm-ar")
                if (bin.isNotEmpty()) environment("PATH", "$bin${File.pathSeparator}${System.getenv("PATH")}")
            }
            target.endsWith("-android") -> {
                val ndk = providers.environmentVariable("ANDROID_NDK_HOME").orNull
                val bin = "$ndk/toolchains/llvm/prebuilt/${if (hostOs == "macos") "darwin" else "linux"}-x86_64/bin"
                val cc = "$bin/${target}24-clang"
                environment("${prefix}_LINKER", cc)
                environment("CC_$key", cc)
                environment("AR_$key", "$bin/llvm-ar")
                environment("${prefix}_RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
                doFirst { require(file(cc).isFile) { "Set ANDROID_NDK_HOME to an Android NDK installation" } }
            }
            target.endsWith("-freebsd") -> {
                val root = providers.environmentVariable("FREEBSD_SYSROOTS").orNull
                val sysroot = "$root/freebsd-amd64"
                val llvm = providers.environmentVariable("LLVM_BIN").orNull?.let { "$it/" } ?: ""
                val ld = if (llvm.isEmpty()) "lld" else "${llvm}ld.lld"
                environment("CC_$key", "clang")
                environment("CFLAGS_$key", "--target=$target --sysroot=$sysroot")
                environment("AR_$key", "${llvm}llvm-ar")
                environment("${prefix}_LINKER", "clang")
                environment("${prefix}_RUSTFLAGS", "-C link-arg=--target=$target -C link-arg=--sysroot=$sysroot -C link-arg=-fuse-ld=$ld")
                doFirst { require(file("$sysroot/usr/include").isDirectory) { "Missing FreeBSD sysroot: $sysroot" } }
            }
        }
    }
}

val stageNatives = tasks.register<Sync>("stageNatives") {
    group = "build"
    description = "Stages the selected native libraries for the mod jars."
    duplicatesStrategy = DuplicatesStrategy.FAIL
    if (mode == "none") {
        from(layout.projectDirectory.dir("prebuilt")) {
            into("natives")
            include(selected.map { "$it/${library(it)}" })
        }
    } else {
        for (platform in selected) {
            // Release builds must use the explicit target spec and linker env even
            // when the host arch matches: Windows hosts default to MSVC, not GNU.
            val task = if (mode == "host" && platform == host) cargoBuild else crossBuilds.getValue(platform)
            from(task) { into("natives/$platform") }
        }
    }
    into(layout.buildDirectory.dir("staged"))
}

val packed = layout.buildDirectory.dir("packed")
val packNatives = tasks.register("packNatives") {
    group = "build"
    description = "Shares a compression dictionary across native libraries for each CPU."
    inputs.dir(stageNatives.map { it.destinationDir }).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("platforms", selected)
    outputs.dir(packed)
    doLast {
        val source = stageNatives.get().destinationDir.resolve("natives")
        val output = packed.get().asFile.resolve("natives/keel")
        packed.get().asFile.deleteRecursively()
        output.mkdirs()
        val index = StringBuilder()
        for ((cpu, group) in selected.groupBy { it.split('-')[1] }.toSortedMap()) {
            val filters = mutableListOf<FilterOptions>()
            when (cpu) {
                "x86_64" -> filters.add(X86Options())
                "aarch64" -> filters.add(ARM64Options())
            }
            filters.add(LZMA2Options(6))
            // Prefer common hosts at the start, and keep related ELF binaries adjacent.
            val first = if (cpu == "aarch64") "macos" else "windows"
            val order = listOf(first, "linux", "android", "freebsd", "macos", "windows")
            val sorted = group.sortedWith(compareBy({ order.indexOf(it.substringBefore('-')) }, { it }))
            XZOutputStream(output.resolve("$cpu.xz").outputStream().buffered(), filters.toTypedArray()).use { stream ->
                var offset = 0L
                for (platform in sorted) {
                    val bytes = source.resolve("$platform/${library(platform)}").readBytes()
                    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
                    index.append("$platform=$offset ${bytes.size} $hash\n")
                    stream.write(bytes)
                    offset += bytes.size
                }
            }
        }
        output.resolve("index.properties").writeText(index.toString())
    }
}

configurations.consumable("nativeResources")
artifacts.add("nativeResources", packed) { builtBy(packNatives) }
