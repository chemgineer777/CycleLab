# Garmin FIT SDK uses reflection-free code but has many message classes resolved by number.
-keep class com.garmin.fit.** { *; }
-dontwarn com.garmin.fit.**

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keepclassmembers class dev.cyclelab.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.cyclelab.**$$serializer { *; }
