plugins {
    id("java-library")
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
    exclusiveContent {
        forRepository { maven("https://api.modrinth.com/maven") }
        filter { includeGroup("maven.modrinth") }
    }
}

val minecraftVersion = providers.gradleProperty("minecraftVersion").getOrElse("26.2")
val paperApi = "io.papermc.paper:paper-api:" + when (minecraftVersion) {
    "26.2" -> "26.2.build.119-stable"
    "26.4" -> "26.4.build.60-alpha"
    else -> error("No pinned Paper API for Minecraft $minecraftVersion")
}
if (minecraftVersion != "26.2") {
    layout.buildDirectory.set(layout.projectDirectory.dir("build/paper-$minecraftVersion"))
}

sourceSets.main { java.srcDir("src/paper-$minecraftVersion/java") }

val pluginCache = layout.projectDirectory.dir("runtime/minigame-libs")
val minigamePlugins = tasks.register<Exec>("fetchMinigamePlugins") {
    val windows = System.getProperty("os.name").startsWith("Windows")
    commandLine(if (windows) listOf("py", "-3", "ops/install-minigame-plugins.py")
                else listOf("python3", "ops/install-minigame-plugins.py"))
    if (gradle.startParameter.isOffline) args("--offline")
    inputs.files("ops/install-minigame-plugins.py", "server-assets/minigames/plugins.json")
    outputs.dir(pluginCache)
}

// Standalone plugins bundle older Adventure classes. Only their own API belongs on Hill's compile path.
val minigameApi by tasks.registering(Sync::class) {
    dependsOn(minigamePlugins)
    val manifest = providers.fileContents(layout.projectDirectory.file("server-assets/minigames/plugins.json")).asText.get()
    val plugins = groovy.json.JsonSlurper().parseText(manifest) as List<*>
    for (entry in plugins) from(zipTree(pluginCache.file((entry as Map<*, *>)["file"] as String)))
    include("io/github/a5h73y/parkour/**", "tntrun/**", "spleef/**", "net/xtb7/jumpPad/**", "de/leonhard/storage/**")
    into(layout.buildDirectory.dir("minigame-api"))
}

dependencies {
    val gameApis = files(minigameApi)
    implementation("net.kyori:adventure-nbt:5.2.0")
    implementation("at.yawk.lz4:lz4-java:1.11.2")
    implementation("com.nimbusds:oauth2-oidc-sdk:11.38.2")
    implementation("io.nayuki:qrcodegen:1.8.0")
    implementation("com.modernmt.text:profanity-filter:1.0.1") // Multilingual chat moderation vocabulary
    compileOnly(paperApi)
    compileOnly("maven.modrinth:worldedit:YFnqiUlL") // Official WorldEdit Bukkit 7.4.6
    testImplementation(paperApi)
    testImplementation("maven.modrinth:worldedit:YFnqiUlL")
    testImplementation(platform("org.junit:junit-bom:6.0.1"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.23.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    compileOnly(gameApis)
    testRuntimeOnly(gameApis)
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

tasks {
    jar {
        duplicatesStrategy = DuplicatesStrategy.EXCLUDE
        from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
        configurations.runtimeClasspath.get().filter { it.extension == "jar" }.forEach { dependency ->
            from(zipTree(dependency)) {
                include("META-INF/LICENSE*", "META-INF/NOTICE*", "LICENSE*", "NOTICE*")
                eachFile { path = "META-INF/third-party/${dependency.name}/$name" }
                includeEmptyDirs = false
            }
        }
        exclude("META-INF/*.SF", "META-INF/*.RSA", "META-INF/*.DSA", "module-info.class", "META-INF/versions/**/module-info.class")
    }
    withType<JavaCompile>().configureEach {
        options.release = 25
        options.encoding = "UTF-8"
    }

    test {
        useJUnitPlatform()
    }

    processResources {
        val props = mapOf("version" to version, "minecraftVersion" to minecraftVersion)
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
