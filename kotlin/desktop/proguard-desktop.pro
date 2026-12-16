# Shrinking rules shared by the suite's Compose Desktop release builds (the suite's size and
# start-up budgets; specs/release-workflow.md, "Desktop shrinking and start-up"), from
# KS JaiPlayer's rules. Compose Desktop adds its own rules for Compose and Kotlin; these keep
# what is reached by reflection or native code. An app adds its own rules in its own file.
# Unused library code is removed; names stay (no obfuscation), so stack traces read as before.

-dontobfuscate

# The suite's own code, kept whole: found by name (plugins, ServiceLoader, JNA).
-keep class com.ks.** { *; }

# JNA: its own classes, and every interface, structure and callback mapped to native code.
-keep class com.sun.jna.** { *; }
-keep class * implements com.sun.jna.Library { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class * extends com.sun.jna.Structure { *; }
-dontwarn com.sun.jna.**

# Coroutines' Swing dispatcher is found through ServiceLoader.
-keep class kotlinx.coroutines.swing.** { *; }
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory { *; }
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler { *; }
-dontwarn kotlinx.coroutines.**

# Skia (Compose's renderer) is reached from native code.
-keep class org.jetbrains.skia.** { *; }
-keep class org.jetbrains.skiko.** { *; }

# JDK macOS classes some apps reach by reflection.
-dontwarn com.apple.eawt.**
