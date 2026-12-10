plugins {
    alias(libs.plugins.liminspace.android.library)
}

android {
    namespace = "dev.liminspace.engine.vcam"
}

dependencies {
    // LSPosed provides the Xposed API at runtime. Never package the stub jar
    // into the APK — it only exists so the hook compiles.
    compileOnly(files("libs/xposed-api-82.jar"))
    implementation(libs.kotlinx.coroutines.android)
    testImplementation(libs.junit)
}
