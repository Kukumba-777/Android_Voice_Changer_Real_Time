plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.liminspace.android.compose)
}

android {
    namespace = "dev.liminspace.core.ui"
}

dependencies {
    api(project(":core:common"))
    api(project(":domain"))

    api(libs.androidx.core.ktx)
    api(libs.androidx.appcompat)
    api(libs.bundles.lifecycle)
}
