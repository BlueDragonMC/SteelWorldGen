plugins {
    application
    alias(libs.plugins.shadow)
}

repositories {
    mavenCentral()
    maven(url = "https://central.sonatype.com/repository/maven-snapshots/") {
        content {
            includeModule("net.minestom", "minestom")
        }
    }
}

val worldgenProvider = ((findProperty("worldgenProvider") as String?) ?: "steel").lowercase()

dependencies {
    implementation(libs.minestom)
    implementation(project(":minestom"))

    if (worldgenProvider == "calcite") {
        runtimeOnly(project(":native-calcite"))
    } else {
        runtimeOnly(project(":native-steel"))
    }
}

testing {
    suites {
        val test = named<JvmTestSuite>("test") {
            useJUnitJupiter(libs.versions.junit.get())
        }
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.versions.jvm.get().toInt())
    }
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

tasks.shadowJar {
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    mergeServiceFiles()
    // The demo jar's entry point is Bench, which dispatches on the environment:
    //   PREGEN_SIZE=N  -> square pregen benchmark (Steel harness markers)
    //   otherwise      -> the playable server
    mainClass.set("com.bluedragonmc.steelworldgen.demo.Bench")
    archiveFileName.set(if (worldgenProvider == "calcite") "demo-calcite-all.jar" else "demo-all.jar")
}

application {
    mainClass.set("com.bluedragonmc.steelworldgen.demo.Main")
}

tasks.run {
    jvmArgs("-Dminestom.chunk-view-distance=16")
    systemProperty("worldgen.provider", worldgenProvider)
}
