package uy.kohesive.injekt

import uy.kohesive.injekt.api.InjektFactory
import uy.kohesive.injekt.api.InjektScope

/**
 * Minimal Injekt compatibility shim used by Tachiyomi/Mihon extensions
 * to obtain Application and NetworkHelper from the host app.
 */
object Injekt : InjektFactory by InjektScope

inline fun <reified T : Any> injectLazy(): Lazy<T> = lazy { InjektScope.get<T>() }
