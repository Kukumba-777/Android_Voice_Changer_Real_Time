plugins {
    alias(libs.plugins.liminspace.android.feature)
}

android {
    namespace = "dev.liminspace.feature.home"
}

dependencies {
    implementation(project(":core:root"))
}
