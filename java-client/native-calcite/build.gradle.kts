plugins {
    id("java-library-conventions")
    id("publishing-conventions")
}

tasks.processResources {
    val providerPath = providers.gradleProperty("calciteProvider").orNull
        ?: throw GradleException(
            "Missing -PcalciteProvider=<path>. Run this through mise (for example " +
                "`mise run test-calcite`) so the provider binary is selected for you."
        )
    val binary = project.rootProject.file(providerPath)
    inputs.property("calciteProvider", binary.absolutePath)
    inputs.property("calciteProviderExists", binary.isFile)
    inputs.file(binary).optional()

    doFirst {
        if (!binary.isFile) {
            logger.warn(
                "calcite-provider executable not found at ${binary.path}; " +
                    "this jar will not contain the Calcite native. " +
                    "Build it with `mise run compile-calcite --release`."
            )
        }
    }
    if (binary.isFile) {
        from(binary) {
            into("native")
            rename { "worldgen-provider" }
        }
    }
    from(project.rootProject.file("../calcite-provider/LICENSE-CALCITE")) {
        into("META-INF")
        rename { "LICENSE-Calcite.txt" }
    }
    from(project.rootProject.file("../calcite-provider/NOTICE")) {
        into("META-INF")
        rename { "NOTICE-Calcite.txt" }
    }
}
