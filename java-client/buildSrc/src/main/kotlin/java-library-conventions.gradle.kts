import org.gradle.api.plugins.jvm.JvmTestSuite
import org.gradle.jvm.toolchain.JavaLanguageVersion

plugins {
    java
    `java-library`
}

group = "com.bluedragonmc"

val libs = extensions.getByType<VersionCatalogsExtension>().named("libs")

repositories {
    mavenLocal()
    mavenCentral()
    maven(url = "https://central.sonatype.com/repository/maven-snapshots/") {
        content {
            includeModule("net.minestom", "minestom")
            includeModule("net.minestom", "testing")
            includeModule("net.minestom", "data")
        }
    }
    maven(url = "https://reposilite.bluedragonmc.com/releases")
}

testing {
    suites {
        val test = named<JvmTestSuite>("test") {
            useJUnitJupiter(libs.findVersion("junit").get().requiredVersion)
        }
    }
}

tasks.test {
    testLogging.showStandardStreams = true
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(libs.findVersion("jvm").get().requiredVersion.toInt())
    }
}
