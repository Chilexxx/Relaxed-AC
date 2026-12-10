// Velocity proxy module: network-wide alerts, cross-zone profiles, proxy-level checks.
tasks.withType<JavaCompile>().configureEach { options.release.set(21) }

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
