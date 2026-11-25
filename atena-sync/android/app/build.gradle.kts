import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.openappslabs.sync"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.openappslabs.atena.sync"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        create("release") {
            val localPropertiesFile = rootProject.file("local.properties")
            if (localPropertiesFile.exists()) {
                val properties = Properties()
                properties.load(FileInputStream(localPropertiesFile))
                val keyPath = properties.getProperty("storeFile")
                if (!keyPath.isNullOrBlank()) {
                    storeFile = file(keyPath)
                    storePassword = properties.getProperty("KEYSTORE_PASSWORD")
                        ?: properties.getProperty("JOTTER_KEYSTORE_PASSWORD")
                    keyAlias = properties.getProperty("KEY_ALIAS")
                        ?: properties.getProperty("JOTTER_KEY_ALIAS")
                    keyPassword = properties.getProperty("KEY_PASSWORD")
                        ?: properties.getProperty("JOTTER_KEY_PASSWORD")
                }
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (rootProject.file("local.properties").exists()) {
                val properties = Properties()
                properties.load(FileInputStream(rootProject.file("local.properties")))
                if (!properties.getProperty("storeFile").isNullOrBlank()) {
                    signingConfig = signingConfigs.getByName("release")
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes += setOf("META-INF/INDEX.LIST", "META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    implementation("io.ktor:ktor-server-core:3.0.3")
    implementation("io.ktor:ktor-server-cio:3.0.3")
    implementation("io.ktor:ktor-server-content-negotiation:3.0.3")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.0.3")
    implementation("io.ktor:ktor-server-status-pages:3.0.3")
    implementation("io.ktor:ktor-server-call-logging:3.0.3")
    implementation("io.ktor:ktor-client-core:3.0.3")
    implementation("io.ktor:ktor-client-cio:3.0.3")
    implementation("io.ktor:ktor-client-content-negotiation:3.0.3")

    // Desktop uses org.xerial sqlite-jdbc (JNI). On Android that ship has no
    // ARM natives in the APK — use SQLDroid over the platform SQLite instead.
    implementation("org.sqldroid:sqldroid:1.0.3")
    implementation("org.slf4j:slf4j-android:1.7.36")
}
