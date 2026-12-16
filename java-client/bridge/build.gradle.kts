plugins {
    id("java-library-conventions")
    id("publishing-conventions")
}

dependencies {
    testRuntimeOnly(project(":native-steel"))
}

tasks.processResources {
    from(rootProject.file("../LICENSE-Apache-2.0")) {
        into("META-INF")
        rename { "LICENSE-Apache-2.0.txt" }
    }
}
