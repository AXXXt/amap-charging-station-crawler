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
        minSdk = 29
        targetSdk = 35
        versionCode = 15
        versionName = "0.2.13"
        ndk { abiFilters += "arm64-v8a" }
    }
    sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("stationAssets"))
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation(files("libs/onnxruntime-android-1.20.0.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.named("preBuild") { dependsOn(catalog) }
