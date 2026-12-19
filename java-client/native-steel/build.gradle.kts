plugins {
    id("java-library-conventions")
    id("publishing-conventions")
}

requireProviderPropertyForPublishing("steelProvider")

tasks.processResources {
    val binary = project.providerBinary(
        "steelProvider",
        "../steel-provider/target/debug/steel-provider",
    )
    inputs.property("steelProvider", binary.absolutePath)
    inputs.property("steelProviderExists", binary.isFile)
    inputs.file(binary).optional()

    doFirst {
        if (!binary.isFile) {
            throw GradleException(
                "steel-provider executable not found at ${binary.path}. " +
                    "Build it first, e.g. `mise run compile-steel --release`."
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
