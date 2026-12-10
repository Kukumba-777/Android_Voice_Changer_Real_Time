plugins {
    alias(libs.plugins.liminspace.android.feature)
}

android {
    namespace = "dev.liminspace.feature.files"
}

dependencies {
    implementation(libs.kotlinx.coroutines.android)
}
