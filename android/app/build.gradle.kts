plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val macIp = providers.gradleProperty("folioMacIp").orNull
val octets = macIp?.split('.').orEmpty()
require(macIp == null || (octets.size == 4 && octets.all {
    val value = it.toIntOrNull()
    value != null && value in 0..255 && it == value.toString()
} && octets[0] == "100" && octets[1].toInt() in 64..127)) {
    "Set -PfolioMacIp=<Mac Tailscale IPv4> in 100.64.0.0/10"
}

android {
    namespace = "dev.kiri.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.folio.android"
        buildConfigField("String", "MAC_IP", "\"${macIp.orEmpty()}\"")
        minSdk = 30
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.01.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.window:window:1.3.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // The scanner brings in Fragment 1.0.0, which predates Activity Result permissions.
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}