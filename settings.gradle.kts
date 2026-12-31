import keel.games
import keel.paperTargets

pluginManagement {
    repositories {
        gradlePluginPortal()
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        maven("https://maven.neoforged.net/releases/") { name = "NeoForge" }
        maven("https://maven.kikugie.dev/releases") { name = "KikuGie" }
    }
    includeBuild("build-logic")
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("keel.targets")
    id("dev.kikugie.stonecutter") version "0.10.1"
}

rootProject.name = "keel"

include(":native", ":java:core", ":java:netty", ":platform:paper")
for (paper in paperTargets) {
    val path = ":platform:paper:${paper.name}"
    include(path)
    project(path).projectDir = file("platform/paper/versions/${paper.name}")
}

stonecutter {
    for ((controller, versions) in games.groupBy { it.controller }) {
        create(":platform:$controller") {
            for (game in versions) for (loader in game.loaders) {
                val node = version("${game.minecraft}-$loader", game.minecraft)
                if (controller == "modern") node.buildscript = game.buildScript(loader)
            }
            vcsVersion = if (controller == "legacy") "1.16.5-forge" else "1.21.1-fabric"
        }
    }
}
