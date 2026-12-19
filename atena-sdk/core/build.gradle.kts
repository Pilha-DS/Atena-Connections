plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `maven-publish`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    // Build with the JDK that is installed, emit JVM 17 bytecode so the same
    // artifact is consumable by desktop (21) and Android (17).
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":security"))
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("io.ktor:ktor-client-core:3.0.3")
    api("io.ktor:ktor-server-core:3.0.3")

    implementation("io.ktor:ktor-client-cio:3.0.3")
    implementation("io.ktor:ktor-client-websockets:3.0.3")
    implementation("io.ktor:ktor-client-content-negotiation:3.0.3")
    implementation("io.ktor:ktor-server-cio:3.0.3")
    implementation("io.ktor:ktor-server-content-negotiation:3.0.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.0.3")
    implementation("io.ktor:ktor-server-status-pages:3.0.3")
    implementation("org.slf4j:slf4j-api:1.7.36")

    testImplementation(kotlin("test"))
    testImplementation("net.java.dev.jna:jna:5.17.0")
    testImplementation("io.ktor:ktor-server-test-host:3.0.3")
    testImplementation("io.ktor:ktor-client-content-negotiation:3.0.3")
}

tasks.test {
    useJUnitPlatform()
    val rustLibraryDir = rootProject.projectDir.parentFile.resolve("atena-core/target/release")
    systemProperty("jna.library.path", rustLibraryDir.absolutePath)
}

publishing {
    publications {
        create<MavenPublication>("release") {
            artifactId = "atena-sdk-core"
            from(components["java"])
        }
    }
}
