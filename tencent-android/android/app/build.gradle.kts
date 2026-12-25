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
        versionCode = 16
        versionName = "0.2.14"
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
    constraints {
        implementation("com.google.errorprone:error_prone_annotations:2.27.0")
    }
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation(files("libs/onnxruntime-android-1.20.0.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

tasks.named("preBuild") { dependsOn(catalog) }
