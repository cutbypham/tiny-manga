# R8 keep rules for tiny-manga + user-installed extension APKs.
# Extensions loaded dynamically via PathClassLoader depend on these
# host contracts and shared runtime libraries remaining intact.

-keep class eu.kanade.tachiyomi.source.** { *; }
-keep interface eu.kanade.tachiyomi.source.** { *; }
-keep class eu.kanade.tachiyomi.network.** { *; }

-keep class okhttp3.** { *; }
-keep interface okhttp3.** { *; }
-dontwarn okhttp3.**
-dontwarn okio.**

-keep class org.jsoup.** { *; }
-dontwarn org.jsoup.**

-keep class rx.** { *; }
-keep interface rx.** { *; }
-dontwarn rx.**
-dontwarn sun.misc.Unsafe
