plugins {
    id("com.android.library") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.2.21" apply false
}

// The SDK is consumed as an artifact: `./gradlew publishToMavenLocal` puts
// com.openappslabs.atena:atena-sdk-{core,jvm,android}:0.2.0 in ~/.m2.
allprojects {
    group = "com.openappslabs.atena"
    version = "0.2.0"
}
