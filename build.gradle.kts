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

dependencies {
    implementation("net.kyori:adventure-nbt:5.2.0")
    implementation("at.yawk.lz4:lz4-java:1.11.2")
    implementation("com.nimbusds:oauth2-oidc-sdk:11.38.2")
    implementation("io.nayuki:qrcodegen:1.8.0")
    compileOnly("io.papermc.paper:paper-api:26.2.build.119-stable")
    compileOnly("maven.modrinth:worldedit:YFnqiUlL") // Official WorldEdit Bukkit 7.4.6
    testImplementation("io.papermc.paper:paper-api:26.2.build.119-stable")
    testImplementation("maven.modrinth:worldedit:YFnqiUlL")
    testImplementation(platform("org.junit:junit-bom:6.0.1"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.mockito:mockito-core:5.23.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_25
    targetCompatibility = JavaVersion.VERSION_25
}

val minigamesJar by tasks.registering(Jar::class) {
    archiveFileName.set("HillMinigames.jar")
    destinationDirectory.set(layout.buildDirectory.dir("minigames"))
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(sourceSets.main.get().output.classesDirs) {
        include("org/thehill/hill175/minigames/arena/**", "org/thehill/hill175/minigames/transport/**")
        exclude("org/thehill/hill175/minigames/transport/HubTransport*.class")
    }
    from("src/minigames/resources") {
        expand("version" to project.version)
    }
}

tasks {
    jar {
        finalizedBy(minigamesJar)
        exclude(
            "org/thehill/hill175/minigames/arena/**",
            "org/thehill/hill175/minigames/transport/MinigameServerPlugin*.class",
            "org/thehill/hill175/minigames/transport/Arrivals*.class"
        )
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
        val props = mapOf("version" to version)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
