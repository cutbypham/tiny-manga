package uy.kohesive.injekt

import uy.kohesive.injekt.api.InjektScope

/**
 * Minimal Injekt compatibility shim matching the real top-level JVM signature:
 * `uy.kohesive.injekt.InjektKt.getInjekt()Luy/kohesive/injekt/api/InjektScope;`
 */
var Injekt: InjektScope = InjektScope

inline fun <reified T : Any> injectLazy(): Lazy<T> = lazy { Injekt.get<T>() }
