# Release rules for a plugin that ATAK loads into its own process.
# takdev's own injection of ATAK's core keep rules comes too late to reach R8: this file is R8's whole configuration.
# ATAK requires every rule in this first part: change none of it.

# Plugin classes resolve against ATAK's obfuscated build: reuse its mapping,
# and neither shrink nor optimise.
-dontshrink
-dontoptimize
-dontskipnonpubliclibraryclasses
-applymapping <atak.proguard.mapping>

# Readable stack traces; keep generics, inner classes and annotations.
-keepattributes SourceFile,LineNumberTable,Signature,InnerClasses,*Annotation*
-renamesourcefileattribute SourceFile

# ATAK creates the plugin from assets/plugin.xml; the legacy tool API is found by subclass.
-keep class * implements gov.tak.api.plugin.IPlugin
-keep class * extends com.atak.plugins.impl.AbstractPluginTool

# Platform and framework contracts.
-keep class * implements android.os.Parcelable { public static final android.os.Parcelable$Creator *; }
-keepclassmembers class **.R$* { public static <fields>; }
-keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }
-keepclasseswithmembernames class * { native <methods>; }
-keepclassmembers class * { @org.simpleframework.xml.* *; }
-keep class module-info

# ATAK's opt-out annotation.
-keep,allowobfuscation @interface gov.tak.api.annotation.DontObfuscate
-keep @gov.tak.api.annotation.DontObfuscate class * { *; }
-keepclassmembers class * { @gov.tak.api.annotation.DontObfuscate *; }

# Unique per plugin; takdev's lint rejects the SDK sample's name. Renamed with the plugin.
-repackageclasses atakplugin.OdVoice

# --- Plugin rules below: -keep and -dontwarn only ---
# :audio's kotlin-stdlib ships in the APK for the plugin's own process. Keep it at kotlin.*, where ATAK's copy
# wins inside ATAK's process; -repackageclasses would otherwise move it under atakplugin (plan N13).
-keep class kotlin.** { *; }
# protobuf-lite reads message fields by name, and its jar carries no rules (protobuf's java/lite.md).
-keep class * extends com.google.protobuf.GeneratedMessageLite { *; }
