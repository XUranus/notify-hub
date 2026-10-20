# Add project specific ProGuard rules here.
# By default, the flags in this file are appended to flags specified
# in /sdk/tools/proguard/proguard-android.txt

# Keep data classes for Gson
-keep class com.notifyhub.client.data.** { *; }
-keepclassmembers class com.notifyhub.client.data.** { *; }

# Keep Gson
-keepattributes Signature
-keepattributes *Annotation*
-dontwarn sun.misc.**
-keep class com.google.gson.** { *; }

# ── Gson-deserialized types outside data/ ──
#
# R8 cannot see reflective instantiation. QrConnectData is only ever constructed by
# Gson.fromJson, so with minification on the optimiser concluded it was never instantiated and
# marked it *abstract* — which makes Gson throw
#
#   JsonIOException: Abstract classes can't be instantiated!
#   Class name: y4.g2
#
# the moment a QR code is scanned, crashing the QR-login path.
#
# Minification was switched on for the release build without auditing these rules, so this class
# needs an explicit keep. Anything else Gson instantiates reflectively must be listed here too —
# the rule below is deliberately explicit rather than a wildcard on `ui`, so that adding a new
# deserialised type is a conscious decision rather than a silent dependency on a broad rule.
-keep class com.notifyhub.client.ui.QrConnectData { *; }
-keepclassmembers class com.notifyhub.client.ui.QrConnectData {
    <init>(...);
    <fields>;
}

# Belt and braces for the whole app: a class R8 decides to make abstract, or whose no-arg
# constructor it removes, is exactly what breaks reflective deserialisation. Keeping every
# @Keep-annotated type makes that an opt-in decision at the declaration site.
-keep @androidx.annotation.Keep class * { *; }
-keepclassmembers class * {
    @androidx.annotation.Keep <init>(...);
    @androidx.annotation.Keep <fields>;
}
