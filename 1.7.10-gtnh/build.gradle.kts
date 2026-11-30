import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.Copy
import org.gradle.api.tasks.compile.JavaCompile
import org.gradle.jvm.tasks.Jar

plugins {
    id("com.gtnewhorizons.gtnhconvention")
}

extra["modVersion"] = "2.7.1"
version = "2.7.1"

sourceSets {
    named("main") {
        java.setSrcDirs(
            listOf(
                "src/main/java",
                rootProject.file("../muonium-common/src/main/java"),
                rootProject.file("../mpparty-common/src/main/java"),
                rootProject.file("../mpserver-core/src/main/java"),
            )
        )
        // LanMpPlatform in mpparty-common targets 1.20.1+ Mojang server classes; 1.7.10 provides its own.
        java.exclude("com/muoniumplayer/party/lan/LanMpPlatform.java")

        resources.setSrcDirs(
            listOf(
                "src/main/resources",
                rootProject.file("../muonium-common/src/main/resources"),
            )
        )
        resources.exclude("**/__pycache__/**", "**/*.pyc", "**/*.pyo")
    }
}

configurations.configureEach {
    // GTNH 2.8.4 & 2.9.0 both ship Gson 2.10.1 at runtime.
    resolutionStrategy.force("com.google.code.gson:gson:2.10.1")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xmaxerrs", "500"))
}

tasks.named<Jar>("sourcesJar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
