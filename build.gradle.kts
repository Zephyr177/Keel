import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import keel.gameFor
import keel.paperFor

plugins { base }

tasks.check { dependsOn(gradle.includedBuild("build-logic").task(":test")) }

// LaunchWrapper uses .lang files. Bare Fabric Loader can also read these directly
// when no resource loader has registered the mod's language pack.
tasks.register("generateHudLabels") {
    val languages = layout.projectDirectory.dir("platform/modern/src/main/resources/assets/keel/lang")
    val output = layout.buildDirectory.dir("generated/hudLabels")
    inputs.dir(languages).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(output)
    doLast {
        val dir = output.get().asFile
        dir.mkdirs()
        for (file in languages.asFile.listFiles().orEmpty().filter { it.extension == "json" }) {
            val values = (JsonSlurper().parse(file, "UTF-8") as Map<*, *>).filterKeys {
                val key = it.toString()
                key.startsWith("key.keel.") || key.startsWith("keel.traffic.") ||
                    key.startsWith("keel.debug.") || key.startsWith("keel.recovery.")
            }
            val lines = values.entries.joinToString("\n") { "${it.key}=${it.value}" }
            dir.resolve("${file.nameWithoutExtension}.lang").writeText("keel.name=Keel\n$lines\n")
        }
    }
}

// The same PNG is packaged by every loader and Minecraft version.
tasks.register<Exec>("generateModIcon") {
    val renderer = layout.projectDirectory.file("build-logic/tools/RenderIcon.java")
    val svg = layout.projectDirectory.file("docs/keel.svg")
    val icon = layout.buildDirectory.file("generated/keel/icon.png")
    inputs.files(renderer, svg).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.file(icon)
    commandLine(
        File(System.getProperty("java.home"), "bin/java"), "-Djava.awt.headless=true",
        renderer.asFile, svg.asFile, icon.get().asFile,
    )
}

val modProjects = project(":platform:modern").subprojects + project(":platform:legacy").subprojects +
    project(":platform:paper").subprojects
val modNodes = modProjects.associateBy { it.name }.toSortedMap()
check(modNodes.isNotEmpty() && modNodes.size == modProjects.size) { "Empty or duplicate Minecraft targets" }

// Under configuration on demand, Stonecutter must initialize the parent
// controller before Gradle resolves any dependency on a version project.
val selectedTargets = providers.gradleProperty("keel.targets").orNull?.split(",")
if (selectedTargets != null) {
    require(selectedTargets.all { it in modNodes } && selectedTargets.distinct().size == selectedTargets.size) {
        "Invalid or duplicate keel.targets: $selectedTargets"
    }
    selectedTargets.map { modNodes.getValue(it).parent!!.path }.distinct().forEach { evaluationDependsOn(it) }
}

tasks.register<Sync>("collectModJars") {
    group = "distribution"
    description = "Collects one cross-platform jar per Minecraft version and loader."
    val mode = providers.gradleProperty("keel.natives")
    doFirst {
        check(mode.get() != "host") { "Use -Pkeel.natives=release to build the distribution jars." }
    }
    // Only accept exact project names resolved by the release planner. Keep the
    // full Stonecutter graph intact so its active versions remain available.
    val targets = selectedTargets ?: modNodes.keys
    for (target in targets) {
        val node = modNodes.getValue(target)
        dependsOn("${node.path}:build")
        from(provider { node.layout.buildDirectory.dir("libs").get() }) {
            include("keel-${project.property("mod.version")}+${node.name}.jar")
        }
    }
    into(layout.buildDirectory.dir("bundles"))
    doLast {
        check(destinationDir.listFiles().orEmpty().count { it.extension == "jar" } == targets.size) {
            "Expected one distribution JAR for each of the ${targets.size} selected targets"
        }
    }
}

// Settings creates these nodes from keel.games. Export them without configuring
// every Loom project so a local release preview needs no Minecraft downloads.
tasks.register("releaseTargets") {
    group = "distribution"
    val names = modNodes.keys.toList()
    val catalog = JsonOutput.toJson(names.associateWith { target ->
        val paper = paperFor(target)
        if (paper != null) {
            mapOf(
                "controller" to paper.controller,
                "source" to paper.source,
                "script" to paper.script,
                "chunkBatches" to false,
                "launchWrapper" to false,
            )
        } else {
            val game = gameFor(target)
            val loader = target.substringAfterLast('-')
            mapOf(
                "controller" to game.controller,
                "source" to game.platform(loader),
                "script" to if (game.controller == "modern") game.buildScript(loader) else "build.gradle.kts",
                "chunkBatches" to game.api.chunkBatches,
                "launchWrapper" to game.launchWrapper,
            )
        }
    })
    val output = layout.buildDirectory.file("release/targets.txt")
    val metadata = layout.buildDirectory.file("release/catalog.json")
    inputs.property("catalog", catalog)
    outputs.file(output)
    outputs.file(metadata)
    doLast {
        output.get().asFile.writeText(names.joinToString("\n", postfix = "\n"))
        metadata.get().asFile.writeText(catalog + "\n")
    }
}
