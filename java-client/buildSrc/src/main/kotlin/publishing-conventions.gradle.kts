import java.time.LocalDate
import java.time.format.DateTimeFormatter

plugins {
    java
    `maven-publish`
}

// Shared publishing setup for publishable modules. Artifact coordinates are derived
// from the module name: com.bluedragonmc:steelworldgen-<module>. Modules versioned "dev"
// are not published to the remote repository.
group = "com.bluedragonmc"
version = getPublishingVersion()

val sourcesJar = tasks.register<Jar>("sourcesJar") {
    archiveClassifier.set("sources")
    from(sourceSets.main.get().allJava)
}

val javadocJar = tasks.register<Jar>("javadocJar") {
    archiveClassifier.set("javadoc")
    from(tasks.javadoc)
}

publishing {
    val rootVersion = project.version.toString()
    val inCI = rootVersion != "dev"
    repositories {
        if (inCI) {
            maven {
                name = "reposilite"
                url = uri("https://reposilite.bluedragonmc.com/releases")
                credentials(PasswordCredentials::class)
                authentication {
                    create<BasicAuthentication>("basic")
                }
            }
        }
    }
    publications {
        create<MavenPublication>("maven") {
            groupId = "com.bluedragonmc"
            artifactId = "steelworldgen-${project.name}"
            version = rootVersion

            from(components["java"])
            artifact(sourcesJar)
            artifact(javadocJar)

            pom {
                licenses {
                    if (project.name == "native-steel") {
                        license {
                            name = "GNU Affero General Public License, Version 3"
                            url = "https://www.gnu.org/licenses/agpl-3.0.txt"
                            distribution = "repo"
                        }
                    } else if (project.name == "native-calcite") {
                        license {
                            name = "Apache License, Version 2.0"
                            url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                            distribution = "repo"
                        }
                        license {
                            name = "MIT License"
                            url = "https://opensource.org/license/mit"
                            distribution = "repo"
                        }
                    } else {
                        license {
                            name = "Apache License, Version 2.0"
                            url = "https://www.apache.org/licenses/LICENSE-2.0.txt"
                            distribution = "repo"
                        }
                    }
                }
            }
        }
    }
}

fun isInCI() = System.getenv("CI") != null

fun getPublishingVersion(): String = if (isInCI()) {
    val commitSha = providers.exec {
        commandLine("git", "rev-parse", "--verify", "--short", "HEAD")
    }.standardOutput.asText.get().trim()
    val date = LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE)

    "$date-$commitSha"
} else {
    "dev"
}
