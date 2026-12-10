plugins {
    java
}

allprojects {
    group = "dev.relaxedac"
    version = "1.0.0"
}

subprojects {
    apply(plugin = "java")

    repositories {
        mavenCentral()
        maven("https://hub.spigotmc.org/nexus/content/repositories/snapshots/")
        maven("https://repo.papermc.io/repository/maven-public/")
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.compilerArgs.addAll(listOf("-Xlint:deprecation"))
    }
}

// `./gradlew build` also copies both finished plugin jars into ./release/
val collectRelease by tasks.registering(Copy::class) {
    group = "build"
    description = "Copies the finished plugin jars into ./release/"
    dependsOn(":bukkit:jar", ":velocity:jar")
    from(project(":bukkit").tasks.named("jar"))
    from(project(":velocity").tasks.named("jar"))
    into(layout.projectDirectory.dir("release"))
}

tasks.named("build") {
    description = "Builds and tests everything, then puts the plugin jars in ./release/"
    dependsOn(subprojects.map { it.tasks.named("build") })
    finalizedBy(collectRelease)
}
