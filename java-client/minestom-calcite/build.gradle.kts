plugins {
    id("java-library-conventions")
}

repositories {
    maven(url = "https://reposilite.bluedragonmc.com/releases")
}

val steelProvider = project.providerBinary(
    "steelProvider",
    "../steel-provider/target/debug/steel-provider",
)
val calciteProvider = project.providerBinary(
    "calciteProvider",
    "../calcite-provider/target/debug/calcite-provider",
)

dependencies {
    api(project(":minestom"))
    compileOnly(libs.minestom)
    testImplementation(libs.minestom)
    testRuntimeOnly(project(":native-calcite"))
}

tasks.test {
    systemProperty("steel.provider", steelProvider.absolutePath)
    systemProperty("calcite.provider", calciteProvider.absolutePath)
}
