plugins {
    id("java-library-conventions")
    id("publishing-conventions")
}

tasks.processResources {
    val providerPath = providers.gradleProperty("steelProvider").orNull
        ?: throw GradleException(
            "Missing -PsteelProvider=<path>. Run this through mise (for example " +
                "`mise run build`) so the provider binary is selected for you."
        )
    val binary = project.rootProject.file(providerPath)

    doFirst {
        if (!binary.isFile) {
            throw GradleException(
                "steel-provider executable not found at ${binary.path}. " +
                    "Build it first, e.g. `mise run compile-steel --release --static`."
            )
        }
    }
    from(binary) {
        into("native")
        rename { "worldgen-provider" }
    }
    from(project.rootProject.file("../steel-provider/LICENSE-AGPL")) {
        into("META-INF")
        rename { "LICENSE-AGPL.txt" }
    }
}
