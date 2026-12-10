plugins {
    alias(libs.plugins.liminspace.android.library)
    alias(libs.plugins.liminspace.android.hilt)
}

android {
    namespace = "dev.liminspace.engine.rvc"
    ndkVersion = libs.versions.androidNdk.get()
    defaultConfig {
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild.cmake {
            val headers = rootProject.file("ksu-module/src/main/cpp/src")
            arguments(
                "-DANDROID_STL=c++_static",
                "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                "-DLIMINSPACE_CAPTURE_HEADERS=${headers.absolutePath}",
            )
        }
    }
    externalNativeBuild.cmake {
        path = file("src/main/cpp/CMakeLists.txt")
        version = libs.versions.androidCmake.get()
    }
    packaging.jniLibs.keepDebugSymbols += "**/libQnnHtp*Skel.so"
}

dependencies {
    implementation(project(":core:common"))
    implementation(project(":core:root"))
    implementation(project(":domain"))

    // On-device neural inference (ONNX Runtime Mobile) — the RVC pipeline runs here.
    implementation(libs.onnxruntime.android.qnn)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.timber)
    testImplementation(libs.junit)
}
