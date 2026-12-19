import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.publish.maven.tasks.PublishToMavenLocal
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import java.io.File

/**
 * Resolves the native provider executable for [propertyName],
 * preferring Gradle properties and falling back to the default.
 */
fun Project.providerBinary(propertyName: String, defaultRelativePath: String): File {
    val path = providers.gradleProperty(propertyName).orNull ?: defaultRelativePath
    return rootProject.file(path)
}

/**
 * Blocks Maven publishing unless the Gradle properties with the locations of the native binaries are
 * explicitly set. This prevents accidentally publishing artifacts with the default (debug) executables.
 */
fun Project.requireProviderPropertyForPublishing(propertyName: String) {
    val configuredPath = providers.gradleProperty(propertyName).orNull

    fun validate() {
        if (configuredPath == null) {
            throw GradleException(
                "Missing -P$propertyName=<path> for publishing. Pass the provider binary explicitly " +
                    "(for example via `mise run publish`)."
            )
        }
        val binary = rootProject.file(configuredPath)
        if (!binary.isFile) {
            throw GradleException(
                "Provider binary for $propertyName does not exist: ${binary.path}"
            )
        }
    }

    tasks.withType(PublishToMavenLocal::class.java).configureEach {
        doFirst("validate $propertyName is set explicitly") { validate() }
    }
    tasks.withType(PublishToMavenRepository::class.java).configureEach {
        doFirst("validate $propertyName is set explicitly") { validate() }
    }
}
