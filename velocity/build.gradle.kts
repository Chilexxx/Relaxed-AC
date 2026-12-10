// Velocity proxy module: network-wide alerts, cross-zone profiles, proxy-level checks.
tasks.withType<JavaCompile>().configureEach { options.release.set(21) }

// velocity-api 4.x is published with a "Java 25+" Gradle variant attribute. We still emit Java 21
// bytecode (so the jar also runs on Java 21 proxies) and only use API present since Velocity 3.4,
// so let the compile classpath resolve the Java 25 variant.
listOf("compileClasspath", "annotationProcessor").forEach { name ->
    configurations.named(name) {
        attributes { attribute(TargetJvmVersion.TARGET_JVM_VERSION_ATTRIBUTE, 25) }
    }
}

dependencies {
    implementation(project(":common"))
    compileOnly("com.velocitypowered:velocity-api:4.3.1")
    annotationProcessor("com.velocitypowered:velocity-api:4.3.1")
}

tasks.jar {
    archiveBaseName.set("RelaxedAC-Velocity")
    dependsOn(":common:jar")
    from(project(":common").sourceSets.main.get().output)
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
