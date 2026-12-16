plugins {
    id("java-library-conventions")
}

repositories {
    maven(url = "https://reposilite.bluedragonmc.com/releases")
}

fun providerProperty(name: String): String =
    providers.gradleProperty(name).orNull
        ?: throw GradleException(
            "Missing -P$name=<path>. Run this through mise (for example " +
                "`mise run test-calcite`) so the provider binaries are selected for you."
        )

val steelProvider = rootProject.file(providerProperty("steelProvider"))
val calciteProvider = rootProject.file(providerProperty("calciteProvider"))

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
