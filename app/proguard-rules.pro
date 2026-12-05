# Add project specific ProGuard rules here.
# Keep Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.gmusic.app.domain.model.**$$serializer { *; }
-keepclassmembers class com.gmusic.app.domain.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.gmusic.app.domain.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Keep NewPipeExtractor and Rhino (used internally by NewPipe for JS signature decryption)
-keep class org.schabi.newpipe.** { *; }
-dontwarn org.schabi.newpipe.**
-keep class org.mozilla.javascript.** { *; }
-dontwarn org.mozilla.javascript.**
-dontwarn org.jsoup.**

# Keep Media3 PlatformSchedulerService referenced by JobScheduler
-keep class androidx.media3.exoplayer.scheduler.PlatformScheduler$PlatformSchedulerService { *; }
