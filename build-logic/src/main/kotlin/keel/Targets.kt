package keel

enum class Terrain { ANVIL, PALETTED, HEIGHTMAPS, BITSET_SECTIONS, NAMED_NBT, NBT, FIXED_PALETTES, COMPACT, BLOCK_BIOMES }

/** Shared inputs for settings, Stonecutter preprocessing and mod packaging. */
data class Game(
    val minecraft: String,
    val loaders: List<String>,
    val java: Int,
    val terrain: Terrain,
    val netty: String? = null,
    val launchWrapper: Boolean = false,
    val cpwFml: Boolean = false,
    val fml: Int? = null,
    val packFormat: Int? = null,
    val mcp: String? = null,
    val unobfuscated: Boolean = false,
    val extractHud: Boolean = false,
    val recordPos: Boolean = false,
    val recordLight: Boolean = false,
    val loginOptions: Boolean = false,
    val binaryPatches: Boolean = false,
) {
    val shadeExtras get() = fml in listOf(37, 38, 39, 41)
    val api = MinecraftApi(minecraft)
    val controller get() = if (java == 8) "legacy" else "modern"
    val netty40 get() = netty?.startsWith("4.0.") == true

    // NeoForge 47 still uses Forge entrypoints, metadata and SRG mappings.
    fun platform(loader: String) = if (loader == "neoforge" && fml == 47) "forge" else loader

    // ServerTick Reforged relocates the addon. Forgified Fabric API keeps the Fabric package.
    fun fabricLogin(loader: String) = controller == "modern" && !loginOptions &&
        (loader == "fabric" || (loader == "forge" && minecraft == "1.19.2") ||
            (loader == "neoforge" && minecraft == "1.21.1"))

    // Keep the ModDev reference builds on patched Minecraft. Other FML targets
    // share Loom's mapped vanilla classpath with the corresponding Fabric build.
    fun buildScript(loader: String) = when {
        loader == "fabric" -> "build.fabric.gradle.kts"
        loader == "neoforge" && (minecraft == "1.21.1" || binaryPatches) -> "build.neoforge.gradle.kts"
        else -> "build.forge.gradle.kts"
    }

    fun constants(loader: String) = Terrain.entries.associate { "terrain_" + it.name.lowercase() to (it == terrain) } + mapOf(
        "launchwrapper" to launchWrapper,
        "cpwfml" to cpwFml,
        "netty40" to netty40,
        "configuration" to api.configuration,
        "packettypes" to api.packetTypes,
        "ticknanos" to api.tickNanos,
        "debugoverlay" to api.debugOverlay,
        "matrixstack2d" to api.matrixStack2d,
        "nameandid" to api.playerNameAndId,
        "separatehud" to api.separateHud,
        "deltatracker" to api.deltaTracker,
        "keyevent" to api.keyEvent,
        "keycategories" to api.keyCategories,
        "debugcategory" to api.debugCategory,
        "utilpackage" to api.utilPackage,
        "identifier" to api.identifier,
        "srg" to (platform(loader) == "forge" && mcp != null),
        "neofml" to (platform(loader) == "neoforge"),
        "neo_query_envelope" to (platform(loader) == "neoforge" && minecraft in listOf("1.20.2", "1.20.3")),
        "extracthud" to extractHud,
        "recordpos" to recordPos,
        "recordlight" to recordLight,
        "loginoptions" to loginOptions,
        "fabriclogin" to fabricLogin(loader),
    )
}

private val forge = listOf("forge")
private val fabricForge = listOf("fabric", "forge")
private val fabricAndNeo = listOf("fabric", "neoforge")
private val allLoaders = listOf("fabric", "forge", "neoforge")

val games = listOf(
    Game("1.7.10", forge, 8, Terrain.ANVIL, netty = "4.0.10", launchWrapper = true, cpwFml = true),
    Game("1.12.2", forge, 8, Terrain.PALETTED, netty = "4.1.9", launchWrapper = true),
    Game("1.16.5", listOf("forge", "fabric"), 8, Terrain.HEIGHTMAPS, netty = "4.1.25"),
    Game("1.17", listOf("fabric"), 16, Terrain.BITSET_SECTIONS),
    Game("1.17.1", fabricForge, 16, Terrain.BITSET_SECTIONS, fml = 37, packFormat = 7, mcp = "1.17.1-20210706.113038"),
    Game("1.18", fabricForge, 17, Terrain.NAMED_NBT, fml = 38, packFormat = 8, mcp = "1.18-20211130.085255"),
    Game("1.18.1", fabricForge, 17, Terrain.NAMED_NBT, fml = 39, packFormat = 8, mcp = "1.18.1-20211210.034407"),
    Game("1.18.2", fabricForge, 17, Terrain.NAMED_NBT, fml = 40, packFormat = 8, mcp = "1.18.2-20220404.173914"),
    Game("1.19", fabricForge, 17, Terrain.NAMED_NBT, fml = 41, packFormat = 9, mcp = "1.19-20220607.102129"),
    Game("1.19.1", fabricForge, 17, Terrain.NAMED_NBT, fml = 42, packFormat = 9, mcp = "1.19.1-20220727.212338"),
    Game("1.19.2", fabricForge, 17, Terrain.NAMED_NBT, fml = 43, packFormat = 9, mcp = "1.19.2-20220805.130853"),
    Game("1.19.3", fabricForge, 17, Terrain.NAMED_NBT, fml = 44, packFormat = 12, mcp = "1.19.3-20221207.122022"),
    Game("1.19.4", fabricForge, 17, Terrain.NAMED_NBT, fml = 45, packFormat = 13, mcp = "1.19.4-20230314.122934"),
    Game("1.20", fabricForge, 17, Terrain.NAMED_NBT, fml = 46, packFormat = 15, mcp = "1.20-20230608.053357"),
    Game("1.20.1", allLoaders, 17, Terrain.NAMED_NBT, fml = 47, packFormat = 15, mcp = "1.20.1-20230612.114412"),
    Game("1.20.2", allLoaders, 17, Terrain.NBT, fml = 48, packFormat = 18, mcp = "1.20.2-20230921.100330"),
    Game("1.20.3", allLoaders, 17, Terrain.NBT, fml = 49, packFormat = 22, mcp = "1.20.3-20231205.124940"),
    Game("1.20.4", allLoaders, 17, Terrain.NBT, fml = 49, packFormat = 22, mcp = "1.20.4-20231207.112700"),
    Game("1.20.5", fabricAndNeo, 21, Terrain.NBT, packFormat = 32),
    Game("1.20.6", allLoaders, 21, Terrain.NBT, fml = 50, packFormat = 32),
    Game("1.21", allLoaders, 21, Terrain.NBT, fml = 51, packFormat = 34),
    Game("1.21.1", allLoaders, 21, Terrain.NBT, fml = 52, packFormat = 34),
    Game("1.21.2", fabricAndNeo, 21, Terrain.NBT, packFormat = 42),
    Game("1.21.3", allLoaders, 21, Terrain.NBT, fml = 53, packFormat = 42),
    Game("1.21.4", allLoaders, 21, Terrain.NBT, fml = 54, packFormat = 46),
    Game("1.21.5", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 55, packFormat = 55),
    Game("1.21.6", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 56, packFormat = 63),
    Game("1.21.7", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 57, packFormat = 64),
    Game("1.21.8", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 58, packFormat = 64),
    Game("1.21.9", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 59, packFormat = 69),
    Game("1.21.10", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 60, packFormat = 69),
    Game("1.21.11", allLoaders, 21, Terrain.FIXED_PALETTES, fml = 61, packFormat = 75),
    Game("26.1", allLoaders, 25, Terrain.COMPACT, fml = 62, packFormat = 84, unobfuscated = true,
        extractHud = true, recordPos = true),
    Game("26.1.1", allLoaders, 25, Terrain.COMPACT, fml = 63, packFormat = 84, unobfuscated = true,
        extractHud = true, recordPos = true),
    Game("26.1.2", allLoaders, 25, Terrain.COMPACT, fml = 64, packFormat = 84, unobfuscated = true,
        extractHud = true, recordPos = true),
    Game("26.2", allLoaders, 25, Terrain.COMPACT, fml = 65, packFormat = 88, unobfuscated = true,
        extractHud = true, recordPos = true),
    Game("26.3", allLoaders, 25, Terrain.COMPACT, fml = 66, packFormat = 97, unobfuscated = true,
        extractHud = true, recordPos = true, recordLight = true),
    Game("26.4", allLoaders, 25, Terrain.BLOCK_BIOMES, fml = 67, packFormat = 104, unobfuscated = true,
        extractHud = true, recordPos = true, recordLight = true, loginOptions = true, binaryPatches = true),
    Game("26.4.1", allLoaders, 25, Terrain.BLOCK_BIOMES, fml = 68, packFormat = 104, unobfuscated = true,
        extractHud = true, recordPos = true, recordLight = true, loginOptions = true, binaryPatches = true),
)

fun gameFor(target: String) = games.single { it.minecraft == target.substringBeforeLast('-') }

/** A Paper/Folia plugin target. Plugin code is shared; only the API and layout differ. */
data class PaperTarget(
    val minecraft: String,
    val api: String,
    val apiVersion: String,
    val java: Int,
    val terrain: Terrain,
) {
    val name get() = "$minecraft-paper"
    val controller get() = "paper"
    val source get() = "paper"
    val script get() = "build.gradle.kts"
}

/**
 * Paper builds are published for releases that have a resolvable Paper API artifact.
 * Paper has no 1.21.2, 26.1 or 26.3-pre builds, and the old 1.20.5 POM references an
 * expired adventure-bom SNAPSHOT; those releases are skipped.
 */
val paperTargets = listOf(
    PaperTarget("1.20.6", "1.20.6-R0.1-SNAPSHOT", "1.20", 21, Terrain.NBT),
    PaperTarget("1.21", "1.21-R0.1-SNAPSHOT", "1.21", 21, Terrain.NBT),
    PaperTarget("1.21.1", "1.21.1-R0.1-SNAPSHOT", "1.21", 21, Terrain.NBT),
    PaperTarget("1.21.3", "1.21.3-R0.1-SNAPSHOT", "1.21", 21, Terrain.NBT),
    PaperTarget("1.21.4", "1.21.4-R0.1-SNAPSHOT", "1.21", 21, Terrain.NBT),
    PaperTarget("1.21.5", "1.21.5-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("1.21.6", "1.21.6-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("1.21.7", "1.21.7-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("1.21.8", "1.21.8-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("1.21.9", "1.21.9-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("1.21.10", "1.21.10-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("1.21.11", "1.21.11-R0.1-SNAPSHOT", "1.21", 21, Terrain.FIXED_PALETTES),
    PaperTarget("26.1.1", "26.1.1.build.29-alpha", "26.1", 25, Terrain.COMPACT),
    PaperTarget("26.1.2", "26.1.2.build.74-stable", "26.1", 25, Terrain.COMPACT),
    PaperTarget("26.2", "26.2.build.135-stable", "26.2", 25, Terrain.COMPACT),
    PaperTarget("26.3", "26.3.build.278-stable", "26.3", 25, Terrain.COMPACT),
    PaperTarget("26.4", "26.4.build.71-alpha", "26.4", 25, Terrain.BLOCK_BIOMES),
    PaperTarget("26.4.1", "26.4.1.build.94-beta", "26.4", 25, Terrain.BLOCK_BIOMES),
)

fun paperFor(name: String) = paperTargets.singleOrNull { it.name == name }
