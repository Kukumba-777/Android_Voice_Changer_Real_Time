plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.liminspace.android.hilt)
}

android {
    namespace = "dev.liminspace.core.root"
}

dependencies {
    api(project(":core:common"))

    implementation(libs.bundles.libsu)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
}
