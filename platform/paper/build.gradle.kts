import keel.paperFor
import keel.verifyPaperJar
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.SourceSet
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import org.gradle.language.jvm.tasks.ProcessResources

plugins { base }

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

subprojects {
    val target = name
    val paper = requireNotNull(paperFor(target)) { "Unknown Paper target $target" }
    val modVersion = property("mod.version").toString()
    val modId = property("mod.id").toString()
    val libs = rootProject.extensions.getByType<VersionCatalogsExtension>().named("libs")
    apply(plugin = "java")

    group = property("mod.group").toString()
    version = "$modVersion+$target"
    base.archivesName.set(modId)

    repositories {
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
    }

    val shared = project.parent!!.layout.projectDirectory
    val sourceSets = extensions.getByType<SourceSetContainer>()
    sourceSets.getByName("main").java.srcDir(shared.dir("src/main/java"))
    sourceSets.getByName("main").resources.srcDir(shared.dir("src/main/resources"))
    sourceSets.getByName("test").java.srcDir(shared.dir("src/test/java"))

    val javaExtension = extensions.getByType<JavaPluginExtension>()
    javaExtension.toolchain.languageVersion.set(JavaLanguageVersion.of(25))
    javaExtension.sourceCompatibility = JavaVersion.toVersion(paper.java)
    javaExtension.targetCompatibility = JavaVersion.toVersion(paper.java)

    tasks.withType<JavaCompile>().configureEach {
        options.release.set(paper.java)
        options.encoding = "UTF-8"
    }

    val bundled = configurations.register("bundled") { isTransitive = false }
    dependencies {
        add("compileOnly", "io.papermc.paper:paper-api:${paper.api}")
        add("compileOnly", "io.netty:netty-transport:4.1.97.Final")
        add("compileOnly", "io.netty:netty-codec:4.1.97.Final")
        add("compileOnly", "io.netty:netty-handler:4.1.97.Final")
        add("implementation", project(":java:netty"))
        add("bundled", project(":java:netty"))
        add("bundled", project(path = ":java:core", configuration = "shadowRuntimeElements"))
        add("testImplementation", platform(libs.findLibrary("junit-bom").get()))
        add("testImplementation", libs.findLibrary("junit-jupiter").get())
        add("testRuntimeOnly", libs.findLibrary("junit-launcher").get())
        add("testImplementation", project(":java:netty"))
        add("testImplementation", "io.netty:netty-transport:4.1.97.Final")
        add("testImplementation", "io.netty:netty-codec:4.1.97.Final")
        add("testImplementation", "io.netty:netty-handler:4.1.97.Final")
        add("testCompileOnly", "io.papermc.paper:paper-api:${paper.api}")
    }

    val metadata = mapOf(
        "version" to version.toString(),
        "modVersion" to modVersion,
        "apiVersion" to paper.apiVersion,
        "minecraft" to paper.minecraft,
        "terrain" to paper.terrain.name,
        "author" to property("mod.author"),
        "description" to property("mod.description"),
        "sources" to property("mod.sources"),
    )
    tasks.named<ProcessResources>("processResources") {
        inputs.properties(metadata)
        filesMatching(listOf("plugin.yml", "keel-paper.properties")) {
            expand(metadata)
        }
    }

    tasks.named<Jar>("jar") {
        from(bundled.flatMap { it.elements }.map { files -> files.map { zipTree(it) } }) {
            exclude("META-INF/MANIFEST.MF")
        }
        from(rootProject.file("LICENSE")) { rename { "LICENSE_$modId" } }
        from(rootProject.file("NOTICE")) { rename { "NOTICE_$modId" } }
        manifest {
            attributes(
                "Stonecutter-Node-Project" to target,
                "Implementation-Version" to version.toString(),
                "Keel-Target" to target,
            )
        }
    }

    tasks.named<Test>("test") {
        useJUnitPlatform()
    }

    val verifyArchive = tasks.register("verifyPaperJar") {
        group = "verification"
        description = "Checks the plugin descriptor, main class and bundled natives in the production JAR."
        dependsOn(tasks.named("assemble"))
        val archive = layout.buildDirectory.file("libs/$modId-${version}.jar")
        inputs.file(archive)
        doLast { verifyPaperJar(archive.get().asFile, target, paper, version.toString()) }
    }
    tasks.named("check") { dependsOn(verifyArchive) }
}
