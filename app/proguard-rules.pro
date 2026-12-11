# Keep Xposed entry point
-keep class com.hyperportal.xposed.** { *; }

# Keep kotlinx.serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.hyperportal.core.**$$serializer { *; }
-keepclassmembers class com.hyperportal.core.** {
    *** Companion;
}
-keepclasseswithmembers class com.hyperportal.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
