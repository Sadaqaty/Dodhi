# Keep rules for release builds.
#
# minifyEnabled is currently false, so nothing below is applied yet. The rules
# are here so turning on R8 does not silently break the app: backup/restore
# serialises the Room entities with Gson (reflection based) and the entities
# are also read back after a process restart.

# --- Gson: field names are part of the on-disk backup format ---------------
-keepclassmembers class com.dodhi.data.model.** {
    <fields>;
    <init>(...);
}
-keep class com.dodhi.data.model.** { *; }
-keep class com.google.gson.reflect.TypeToken { *; }
-keep class * extends com.google.gson.reflect.TypeToken
-keepattributes Signature
-keepattributes *Annotation*

# --- Room: generated code is fine, but keep the entity/DAO names ----------
-keep class * extends androidx.room.RoomDatabase
-dontwarn androidx.room.paging.**

# --- WorkManager: workers are instantiated by reflection -------------------
-keep class * extends androidx.work.ListenableWorker { <init>(...); }

# --- Compose / Kotlin ------------------------------------------------------
-dontwarn org.jetbrains.annotations.**
-keepattributes RuntimeVisibleAnnotations, RuntimeVisibleParameterAnnotations
