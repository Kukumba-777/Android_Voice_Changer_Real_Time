# Keep Kotlinx Serialization companion serializers
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.SerializationKt
-keep,includedescriptorclasses class dev.liminspace.**$$serializer { *; }
-keepclassmembers class dev.liminspace.** {
    *** Companion;
}
-keepclasseswithmembers class dev.liminspace.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Hilt
-keep class dagger.hilt.** { *; }
-keep class * extends dagger.hilt.android.HiltAndroidApp
-keep class * extends androidx.lifecycle.ViewModel

# LSPosed loads the module entry point by class name from assets/xposed_init.
-keep class dev.liminspace.engine.vcam.xposed.** { *; }
-keep class de.robv.android.xposed.** { *; }

# MediaPipe Tasks uses JNI + reflection for graph assets.
-keep class com.google.mediapipe.** { *; }
-dontwarn com.google.mediapipe.**

# Filament/gltfio JNI entry points.
-keep class com.google.android.filament.** { *; }
-keep class com.google.android.filament.gltfio.** { *; }
