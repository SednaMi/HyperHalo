# Keep libxposed API 102 entry point & annotations
-dontwarn io.github.libxposed.annotation.**
-dontwarn android.view.CompositionSamplingListener
-adaptresourcefilecontents META-INF/xposed/java_init.list
-keep,allowoptimization,allowobfuscation public class * extends io.github.libxposed.api.XposedModule {
    public <init>();
}
-keep class com.hyperhalo.xposed.** { *; }
-keep class com.hyperhalo.HyperHaloApp { *; }
-keep class com.hyperhalo.HyperHaloApp$Companion { *; }

# Keep cross-process / reflection-targeted classes
-keep class com.hyperhalo.core.PortalBridgeProvider { *; }
-keep class com.hyperhalo.core.PayloadType { *; }
-keep class com.hyperhalo.core.PortalSide { *; }
-keep class com.hyperhalo.core.TargetKind { *; }
-keep class com.hyperhalo.core.IntentCategory { *; }
-keep class com.hyperhalo.core.PortalPrefs { *; }
-keep class com.hyperhalo.core.PortalContentFilter { *; }
-keep class com.hyperhalo.core.HyperMaterialHelper { *; }
-keep class com.hyperhalo.core.HyperLightSoftGlassClient { *; }
-keep class com.hyperhalo.core.HyperLightSoftGlassClient$* { *; }
-keep class com.hyperhalo.core.BootWarmupReceiver { *; }
-keep class com.hyperhalo.overlay.PortalOverlayService { *; }

# Keep kotlinx.serialization models
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.hyperhalo.core.**$$serializer { *; }
-keepclassmembers class com.hyperhalo.core.** {
    *** Companion;
}
-keepclasseswithmembers class com.hyperhalo.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
