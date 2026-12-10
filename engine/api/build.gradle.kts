plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.liminspace.engine.api"
}

dependencies {
    api(project(":domain"))
    api(libs.kotlinx.serialization.json)
}
