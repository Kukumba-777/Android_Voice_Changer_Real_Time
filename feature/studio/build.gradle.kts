plugins {
    alias(libs.plugins.liminspace.android.feature)
}

android {
    namespace = "dev.liminspace.feature.studio"
}

dependencies {
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.kotlinx.coroutines.android)

    implementation(project(":core:root"))
    implementation(project(":engine:avatar"))
    implementation(project(":engine:vcam"))
}
