# Keep libxposed API 102 entry point & annotations
-dontwarn io.github.libxposed.annotation.**
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class com.hyperportal.xposed.** { *; }
-keep class com.hyperportal.HyperPortalApp { *; }
-keep class com.hyperportal.HyperPortalApp$Companion { *; }

# Keep cross-process / reflection-targeted classes
-keep class com.hyperportal.core.PortalBridgeProvider { *; }
-keep class com.hyperportal.core.PayloadType { *; }
-keep class com.hyperportal.core.PortalSide { *; }
-keep class com.hyperportal.core.PortalPrefs { *; }
-keep class com.hyperportal.core.PortalContentFilter { *; }
-keep class com.hyperportal.core.HyperMaterialHelper { *; }
-keep class com.hyperportal.overlay.PortalOverlayService { *; }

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
