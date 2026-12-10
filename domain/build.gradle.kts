plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.liminspace.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.liminspace.domain"
}

dependencies {
    api(project(":core:common"))
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
}
