plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.aurora.facematch"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aurora.facematch"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    androidResources {
        // Wajib agar model AI .tflite & .task tidak dikompresi di dalam APK
        noCompress += listOf("tflite", "task")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")

    // Jetpack Compose (cocok dengan compileSdk 36)
    implementation(platform("androidx.compose:compose-bom:2026.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    // CameraX 1.6.2 (Preview + ImageAnalysis + Kontrol AE/AWB Camera2)
    val cameraxVersion = "1.6.2"
    implementation("androidx.camera:camera-core:$cameraxVersion")
    implementation("androidx.camera:camera-camera2:$cameraxVersion")
    implementation("androidx.camera:camera-lifecycle:$cameraxVersion")
    implementation("androidx.camera:camera-view:$cameraxVersion")

    // MediaPipe Face Landmarker (Offline)
    implementation("com.google.mediapipe:tasks-vision:1.2.2")

    // Google AI Edge LiteRT 2.1.5 (single AAR - bebas konflik namespace litert-api & kompatibel dengan Kotlin 2.2 AGP 9.0.1)
    implementation("com.google.ai.edge.litert:litert:2.1.5")
}
