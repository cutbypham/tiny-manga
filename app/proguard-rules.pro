# R8 keep rules for tiny-manga + user-installed extension APKs.
# Extensions loaded dynamically via PathClassLoader depend on these
# host contracts and shared runtime libraries remaining intact with
# unobfuscated names.
-dontobfuscate

-keep class eu.kanade.tachiyomi.** { *; }
-keep interface eu.kanade.tachiyomi.** { *; }
-keep class uy.kohesive.injekt.** { *; }
-keep interface uy.kohesive.injekt.** { *; }
-keep class androidx.preference.** { *; }

-keep class kotlin.** { *; }
-dontwarn kotlin.**
-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn okhttp3.**
-keep class com.squareup.zstd.** { *; }
-dontwarn com.squareup.zstd.**
-keep class org.brotli.** { *; }
-dontwarn org.brotli.**
-keep class okio.** { *; }
-dontwarn okio.**

-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

-keep class rx.** { *; }
-keep interface rx.** { *; }
-dontwarn rx.**
-dontwarn sun.misc.Unsafe

-keep class kotlinx.serialization.** { *; }
-dontwarn kotlinx.serialization.**
-keep class kotlinx.coroutines.** { *; }
-dontwarn kotlinx.coroutines.**

-keep class org.aomedia.avif.android.** { *; }
-dontwarn org.aomedia.avif.android.**
