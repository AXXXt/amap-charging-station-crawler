plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
val catalog by tasks.registering(Sync::class) {
    from("../../stations.json")
    into(layout.buildDirectory.dir("stationAssets"))
}
android {
    namespace = "com.tigercode.tencentcollector"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.tigercode.tencentcollector"
        minSdk = 30
        targetSdk = 35
        versionCode = 3
        versionName = "0.2.1"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("stationAssets"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies { implementation(files("libs/onnxruntime-android-1.20.0.aar")) }

tasks.named("preBuild") { dependsOn(catalog) }
