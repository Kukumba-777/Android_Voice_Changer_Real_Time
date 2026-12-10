plugins {
    alias(libs.plugins.liminspace.android.feature)
}

android {
    namespace = "dev.liminspace.feature.settings"
}

dependencies {
    implementation(project(":core:root"))
}
