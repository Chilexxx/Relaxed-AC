import groovy.json.JsonSlurper
import java.net.URI
import java.util.zip.ZipFile

// One jar for Paper, Spigot, Purpur and Folia on Minecraft 26.x.
//
// Since 26.1 Minecraft ships unobfuscated, so Paper and Spigot both expose the vanilla
// Mojang class names at runtime. We compile against the *official* Mojang server jar
// (downloaded below) instead of a mapped dev bundle, which keeps the plugin
// fork-agnostic: only vanilla classes + the Spigot API are referenced.

val mcVersion: String by project

tasks.withType<JavaCompile>().configureEach { options.release.set(25) }

val vanillaDir = layout.buildDirectory.dir("vanilla/$mcVersion")

val prepareVanilla by tasks.registering {
    group = "build setup"
    description = "Downloads the official Mojang $mcVersion server jar and extracts classes + libraries for compilation."
    val outDir = vanillaDir
    outputs.dir(outDir)
    doLast {
        val dir = outDir.get().asFile
        val marker = File(dir, ".complete")
        if (marker.exists()) return@doLast
        dir.mkdirs()
        @Suppress("UNCHECKED_CAST")
        val manifest = JsonSlurper().parse(URI("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json").toURL()) as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val versions = manifest["versions"] as List<Map<String, Any>>
        val entry = versions.firstOrNull { it["id"] == mcVersion } ?: error("Minecraft $mcVersion not found in Mojang manifest")
        @Suppress("UNCHECKED_CAST")
        val meta = JsonSlurper().parse(URI(entry["url"] as String).toURL()) as Map<String, Any>
        @Suppress("UNCHECKED_CAST")
        val serverUrl = ((meta["downloads"] as Map<String, Any>)["server"] as Map<String, Any>)["url"] as String
        val bundle = File(dir, "server-bundle.jar")
        logger.lifecycle("Downloading vanilla $mcVersion server from Mojang...")
        URI(serverUrl).toURL().openStream().use { input -> bundle.outputStream().use { input.copyTo(it) } }
        ZipFile(bundle).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory && it.name.endsWith(".jar") && (it.name.startsWith("META-INF/versions/") || it.name.startsWith("META-INF/libraries/")) }
                .forEach { e ->
                    val target = File(dir, "jars/" + e.name.substringAfterLast('/'))
                    target.parentFile.mkdirs()
                    zip.getInputStream(e).use { input -> target.outputStream().use { input.copyTo(it) } }
                }
        }
        bundle.delete()
        marker.writeText("ok")
    }
}

dependencies {
    implementation(project(":common"))
    compileOnly("org.spigotmc:spigot-api:$mcVersion-R0.1-SNAPSHOT")
    compileOnly(fileTree(vanillaDir.map { it.dir("jars") }) { include("*.jar") }.builtBy(prepareVanilla))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.compileJava { dependsOn(prepareVanilla) }

tasks.test { useJUnitPlatform() }

tasks.processResources {
    val props = mapOf("version" to project.version, "mcVersion" to mcVersion)
    inputs.properties(props)
    filesMatching("plugin.yml") { expand(props) }
}

tasks.jar {
    archiveBaseName.set("RelaxedAC-Bukkit")
    dependsOn(":common:jar")
    from(project(":common").sourceSets.main.get().output)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
