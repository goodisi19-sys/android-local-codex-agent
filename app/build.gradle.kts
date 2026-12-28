plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
val emulatorSmoke = providers.gradleProperty("emulatorSmoke").orNull == "true"
android {
    namespace = "io.localcodex.agent"
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    packaging {
        jniLibs.useLegacyPackaging = true
        if (emulatorSmoke) jniLibs.excludes += setOf("**/arm64-v8a/**", "**/armeabi-v7a/**")
    }
    defaultConfig {
        applicationId = "io.localcodex.agent"
        minSdk = 27
        targetSdk = 35
        versionCode = 10
        versionName = "0.10-dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    buildFeatures { compose = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    buildTypes {
        debug { if (emulatorSmoke) applicationIdSuffix = ".smoke" }
        release { isMinifyEnabled = false }
    }
}
androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        if (emulatorSmoke) variant.enable = false
    }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.qualcomm.qti:geniex-android:0.10.0")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
