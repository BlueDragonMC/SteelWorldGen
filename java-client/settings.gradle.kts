plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "steel-worldgen-client"
include("bridge")
include("native-steel")
include("native-calcite")
include("minestom-calcite")
include("minestom")
include("demo")
