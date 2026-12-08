plugins {
    java
}

group = "com.github.vanes430.zenvotifier"
version = "1.0.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://libraries.minecraft.net/") // com.mojang transitives of paper-api (brigadier)
}

dependencies {
    // Paper API 1.21 already ships the Folia scheduler APIs
    // (GlobalRegionScheduler / RegionScheduler / EntityScheduler).
    compileOnly("io.papermc.paper:paper-api:1.21.11-R0.1-SNAPSHOT")
    // Gson ships with the Paper/Bukkit server runtime - do not shade it.
    compileOnly("com.google.code.gson:gson:2.11.0")
}

tasks.withType<JavaCompile> {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

// The native library is NOT bundled into the jar. CI publishes per-platform
// builds as GitHub Release assets; the plugin downloads the matching one on
// first start and injects it into its own jar (see NativeHost).
tasks.processResources {
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand("version" to project.version)
    }
}

tasks.jar {
    archiveFileName.set("ZenVotifier-${project.version}.jar")
}
