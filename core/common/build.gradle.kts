plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.liminspace.android.hilt)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "dev.liminspace.core.common"
    buildFeatures { buildConfig = true }
    defaultConfig {
        buildConfigField("String", "MODULE_ID", "\"${libs.versions.moduleId.get()}\"")
    }
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.coroutines.android)
    api(libs.kotlinx.serialization.json)
    api(libs.timber)
}
