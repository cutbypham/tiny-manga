package uy.kohesive.injekt.api

import java.lang.reflect.Type

abstract class TypeReference<T> {
    val type: Type
        get() = (javaClass.genericSuperclass as java.lang.reflect.ParameterizedType).actualTypeArguments[0]
}

interface InjektFactory {
    fun <R : Any> getInstance(forType: Type): R
}

object InjektScope : InjektFactory {
    private val instances = mutableMapOf<Type, Any>()

    fun <T : Any> registerSingleton(clazz: Class<T>, instance: T) {
        instances[clazz] = instance
    }

    @Suppress("UNCHECKED_CAST")
    override fun <R : Any> getInstance(forType: Type): R {
        return instances[forType] as? R
            ?: throw IllegalStateException("No singleton registered for $forType")
    }

    inline fun <reified T : Any> get(): T = getInstance(T::class.java)
}

inline fun <reified T : Any> InjektFactory.get(): T = getInstance(T::class.java)
inline fun <reified T : Any> InjektFactory.get(key: Any): T = getInstance(T::class.java)
