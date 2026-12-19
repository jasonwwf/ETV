# Add project specific ProGuard rules here.

# ===== Gson: keep ALL classes that Gson reflects into =====
-keep class com.etv.tv.data.** { *; }
-keep class com.etv.tv.** { *; }

# Generic Gson rules
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn sun.misc.**
-keep class com.google.gson.** { *; }
-keep class **$$ExternalSynthetic { *; }
-keepclassmembers,allowshrinking,allowobfuscation class * {
  @com.google.gson.annotations.SerializedName <fields>;
}
