plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.liminspace.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.liminspace.engine.avatar"

    packaging {
        // MediaPipe and Filament both ship native payloads for every ABI. Keep
        // them untouched; the app module decides which ABIs end up in the APK.
        jniLibs.useLegacyPackaging = false
    }
}

dependencies {
    api(project(":domain"))
    api(project(":engine:vcam"))

    implementation(project(":core:common"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.timber)

    // Face landmarker (478 landmarks + blendshapes + head transform matrix).
    implementation(libs.mediapipe.tasks.vision)

    // glTF 2.0 / GLB / VRM renderer.
    implementation(libs.filament.android)
    implementation(libs.gltfio.android)

    testImplementation(libs.junit)
}
