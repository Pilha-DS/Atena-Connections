plugins {
    id("org.jetbrains.kotlin.jvm")
    `maven-publish`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

val atenaCoreDir = rootProject.projectDir.parentFile.resolve("atena-core")
val rustLibrary = atenaCoreDir.resolve("target/release/libatena_core.so")

val cargoBuildRustCore by tasks.registering(Exec::class) {
    workingDir(atenaCoreDir)
    commandLine("cargo", "build", "--release", "-p", "atena-core")
}

tasks.processResources {
    dependsOn(cargoBuildRustCore)
    from(rustLibrary) {
        into("linux-x86-64")
    }
}

dependencies {
    api(project(":core"))
    api("net.java.dev.jna:jna:5.17.0")
    implementation("org.jmdns:jmdns:3.5.12")
    implementation("org.slf4j:slf4j-api:1.7.36")
}

publishing {
    publications {
        create<MavenPublication>("release") {
            artifactId = "atena-sdk-jvm"
            from(components["java"])
        }
    }
}
