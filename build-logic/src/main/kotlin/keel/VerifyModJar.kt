package keel

import groovy.json.JsonSlurper
import java.io.File
import java.util.jar.JarFile

/** Verify the loader-facing metadata after resource expansion and production remapping. */
fun verifyModJar(file: File, game: Game, loader: String) = JarFile(file).use { jar ->
    fun read(path: String): String {
        val entry = checkNotNull(jar.getEntry(path)) { "Missing $path in $file" }
        return jar.getInputStream(entry).bufferedReader().use { it.readText() }
    }
    fun json(path: String) = JsonSlurper().parseText(read(path)) as Map<*, *>
    fun hasClass(name: String) = jar.getEntry(name.replace('.', '/') + ".class") != null
    fun expectVersion(actual: Any?, expected: String) {
        check(actual == expected) { "$file declares Minecraft '$actual', expected '$expected'" }
    }

    val modern = game.controller == "modern"
    val platform = game.platform(loader)
    if (modern && platform != "fabric") {
        val pack = json("pack.mcmeta")["pack"] as Map<*, *>
        val expected = requireNotNull(game.packFormat)
        if (expected < 82) {
            check(pack["pack_format"] == expected) { "Incorrect resource pack format in $file" }
            if (expected >= 65) check(pack["supported_formats"] == listOf(expected, expected)) {
                "Incorrect supported resource pack formats in $file"
            }
        } else check(pack["min_format"] == expected && pack["max_format"] == expected) {
            "Incorrect resource pack format range in $file"
        }
    }
    val configs = when {
        game.launchWrapper -> {
            val info = JsonSlurper().parseText(read("mcmod.info")) as List<*>
            expectVersion((info.single() as Map<*, *>)["mcversion"], game.minecraft)
            val plugin = jar.manifest.mainAttributes.getValue("FMLCorePlugin")
            check(plugin != null && hasClass(plugin)) { "Missing FML core plugin in $file" }
            return@use
        }
        platform == "fabric" -> {
            val metadata = json("fabric.mod.json")
            expectVersion((metadata["depends"] as Map<*, *>)["minecraft"], game.minecraft)
            metadata["mixins"] as List<*>
        }
        else -> {
            val neo = platform == "neoforge"
            val toml = read(if (neo && game.api.neoForgeToml) "META-INF/neoforge.mods.toml" else "META-INF/mods.toml")
            for ((property, path) in mapOf("logoFile" to "keel-logo.png", "catalogueImageIcon" to "keel-icon.png",
                    "catalogueBackground" to "keel-banner.png")) {
                check("$property=\"$path\"" in toml && jar.getEntry(path) != null) { "Missing $property in $file" }
            }
            jar.getInputStream(jar.getEntry("keel-banner.png")).use {
                val image = javax.imageio.ImageIO.read(it)
                check(image.width == 512 && image.height == 256) { "Invalid Catalogue banner size in $file" }
            }
            val minecraft = toml.split("[[dependencies.keel]]").drop(1).single {
                it.lineSequence().any { line -> line.trim() == "modId=\"minecraft\"" }
            }
            expectVersion(minecraft.lineSequence().map { it.trim() }.single { it.startsWith("versionRange=") }
                .substringAfter('=').removeSurrounding("\""), "[${game.minecraft}]")
            if (neo) toml.lineSequence().filter { it.startsWith("config=") }
                .map { it.substringAfter('=').removeSurrounding("\"") }.toList()
            else listOf(jar.manifest.mainAttributes.getValue("MixinConfigs"))
        }
    }
    val expected = if (!modern) listOf("keel.legacy.mixins.json") else buildList {
        add("keel.mixins.json")
        if (platform != "forge") add("keel.$platform.mixins.json")
    }
    check(configs.toSet() == expected.toSet()) { "Expected $expected in $file, found $configs" }
    for (path in expected) {
        val config = json(path)
        val mixins = listOf("mixins", "server", "client").flatMap { config[it] as? List<*> ?: emptyList<Any>() }
        for (name in mixins) {
            val type = "${config["package"]}.$name"
            check(hasClass(type)) { "Missing $type referenced by $path in $file" }
        }
        if (path == "keel.mixins.json") {
            val needsPlugin = platform == "forge" && game.fml != null && (game.shadeExtras || game.fml in 49..59)
            if (platform == "forge" && game.shadeExtras) {
                check(hasClass("dev.keel.internal.mixinextras.MixinExtrasBootstrap")
                        && !hasClass("com.llamalad7.mixinextras.MixinExtrasBootstrap")
                        && jar.getEntry("LICENSE_MixinExtras") != null
                        && jar.getEntry("META-INF/jarjar/metadata.json") == null) {
                    "Invalid relocated MixinExtras in $file"
                }
            }
            val plugin = config["plugin"]
            check(if (needsPlugin) plugin == "dev.keel.mc.mixin.MixinExtrasPlugin" && hasClass(plugin as String)
                  else plugin == null) { "Incorrect MixinExtras bootstrap in $file" }
            for (name in listOf("PlayerChunkSenderMixin", "ChunkMapMixin", "TrackingOrderMixin")) {
                val enabled = if (name == "TrackingOrderMixin") !game.api.chunkBatches else game.api.chunkBatches
                check((name in mixins) == enabled) { "Incorrect $name selection in $file" }
            }
            check(hasClass("dev.keel.mc.metrics.LegacyPacketNames") == !game.api.packetTypes) {
                "Incorrect packet name lookup in $file"
            }
            check(("FabricLoginMixin" in mixins) == game.fabricLogin(loader)) { "Incorrect login mixin in $file" }
        }
    }
}

/** Verify the Bukkit/Paper plugin descriptor, entrypoint and bundled native index. */
fun verifyPaperJar(file: File, target: String, paper: PaperTarget, version: String) = JarFile(file).use { jar ->
    fun read(path: String): String {
        val entry = checkNotNull(jar.getEntry(path)) { "Missing $path in $file" }
        return jar.getInputStream(entry).bufferedReader().use { it.readText() }
    }
    fun hasClass(name: String) = jar.getEntry(name.replace('.', '/') + ".class") != null
    check(jar.manifest.mainAttributes.getValue("Stonecutter-Node-Project") == target) {
        "Wrong Stonecutter target in $file"
    }
    val plugin = read("plugin.yml")
    val lines = plugin.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
    fun value(key: String): String? = lines.firstOrNull { it.startsWith("$key:") }?.substringAfter(':')?.trim()?.removeSurrounding("'")
    check(value("name") == "Keel") { "Incorrect plugin name in $file" }
    check(value("version") == version) { "Incorrect plugin version in $file" }
    check(value("main") == "dev.keel.paper.KeelPaperPlugin") { "Incorrect plugin main class in $file" }
    check(hasClass("dev.keel.paper.KeelPaperPlugin")) { "Missing plugin main class in $file" }
    check(value("api-version") == paper.apiVersion) { "Incorrect api-version in $file" }
    check(lines.any { it == "folia-supported: true" }) { "Missing folia-supported flag in $file" }
    val metadata = read("keel-paper.properties")
    check("minecraft=${paper.minecraft}" in metadata) { "Incorrect minecraft version in $file" }
    check("apiVersion=${paper.apiVersion}" in metadata) { "Incorrect API version in $file" }
    check("terrain=${paper.terrain.name}" in metadata) { "Incorrect terrain layout in $file" }
    check(jar.getEntry("LICENSE_keel") != null && jar.getEntry("NOTICE_keel") != null) {
        "Missing license notices in $file"
    }
    val prefix = "natives/keel/"
    val index = read(prefix + "index.properties").split("\n").filter { it.isNotBlank() }
    check(index.isNotEmpty()) { "Empty native index in $file" }
    for (entry in index) {
        check(Regex("[a-z0-9_-]+=\\d+ [1-9]\\d* [a-f0-9]{64}").matches(entry)) {
            "Invalid native index entry in $file"
        }
    }
    for (cpu in index.map { it.substringBefore('=').split('-')[1] }.distinct()) {
        val entry = jar.getEntry(prefix + cpu + ".xz")
        check(entry != null && entry.size > 0) { "Missing native archive for $cpu in $file" }
    }
}
