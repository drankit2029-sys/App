# ==============================================================================
# TakeOne R8 / ProGuard Rules for Production Release Builds
# ==============================================================================

# Preserve source file names and line numbers in Play Console crash stacktraces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# 1. Room Database Entities, DAOs, and generated implementations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao class * { *; }
-keep class com.takeone.studio.TakeEntity { *; }
-keep class com.takeone.studio.TakeDao { *; }
-keep class com.takeone.studio.TakeDatabase { *; }
-keep class com.takeone.studio.TakeDatabase_Impl { *; }

# 2. WorkManager Workers (instantiated via reflection with (Context, WorkerParameters))
-keep class * extends androidx.work.ListenableWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}
-keep class com.takeone.studio.ConversionWatchdogWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# 3. Custom Views referenced in XML layouts (scoped to TakeOne package)
-keep public class com.takeone.studio.** extends android.view.View {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
    public <init>(android.content.Context, android.util.AttributeSet, int, int);
    public void set*(...);
}

# 4. DSP Processors & Serialization models
-keep class com.takeone.studio.DspChain$* { *; }
-keep class com.takeone.studio.FxParameter$* { *; }
-keep class * extends com.takeone.studio.AudioProcessor { *; }

# 5. Fragments (instantiated via FragmentManager / FragmentFactory reflection; scoped to TakeOne)
-keep public class com.takeone.studio.** extends androidx.fragment.app.Fragment {
    public <init>();
}

# 6. Google Mobile Ads SDK (AdMob) & User Messaging Platform (UMP) Consent SDK
# Both play-services-ads and user-messaging-platform AARs ship their own official
# consumer ProGuard rules; no broad blanket -keep rules are needed here.
-dontwarn com.google.android.gms.ads.**
-dontwarn com.google.android.ump.**
