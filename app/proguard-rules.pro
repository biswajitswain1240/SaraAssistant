-keep class com.google.android.filament.** { *; }
-keep class com.sara.assistant.** { *; }
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}
-dontwarn org.vosk.**
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
