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
    // Build with the installed JDK, emit JVM 17 bytecode for desktop and Android.
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val atenaCoreDir = rootProject.projectDir.parentFile.resolve("atena-core")
val rustLibrary = atenaCoreDir.resolve("target/release/libatena_core.so")
val kotlinBindingsDir = atenaCoreDir.resolve("bindings/kotlin")

val cargoBuildRustCore by tasks.registering(Exec::class) {
    workingDir(atenaCoreDir)
    commandLine("cargo", "build", "--release", "-p", "atena-core")
}

val cargoBuildBindgen by tasks.registering(Exec::class) {
    workingDir(atenaCoreDir)
    commandLine("cargo", "build", "-p", "atena-uniffi-bindgen")
}

val generateRustBindings by tasks.registering(Exec::class) {
    dependsOn(cargoBuildRustCore, cargoBuildBindgen)
    workingDir(atenaCoreDir)
    commandLine(
        "target/debug/atena-uniffi-bindgen",
        "generate",
        rustLibrary.absolutePath,
        "--language", "kotlin",
        "--out-dir", kotlinBindingsDir.absolutePath
    )
}

sourceSets {
    main {
        kotlin.srcDir(kotlinBindingsDir)
    }
}

tasks.named("compileKotlin") {
    dependsOn(generateRustBindings)
}

tasks.named("sourcesJar") {
    dependsOn(generateRustBindings)
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // JNA is supplied by the platform artifacts (JVM jar / Android AAR) at runtime.
    compileOnly("net.java.dev.jna:jna:5.17.0")

    testImplementation(kotlin("test"))
    testImplementation("net.java.dev.jna:jna:5.17.0")
    // BouncyCastle remains only as an independent test oracle for the Rust primitives.
    testImplementation("org.bouncycastle:bcprov-jdk18on:1.80.2")
}

tasks.test {
    useJUnitPlatform()
    dependsOn(cargoBuildRustCore)
    systemProperty("jna.library.path", atenaCoreDir.resolve("target/release").absolutePath)
    systemProperty("uniffi.component.atena_core.libraryOverride", "atena_core")
}

publishing {
    publications {
        create<MavenPublication>("release") {
            artifactId = "atena-sdk-security"
            from(components["java"])
        }
    }
}
