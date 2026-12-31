package uy.kohesive.injekt.api

import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.util.concurrent.ConcurrentHashMap

interface TypeReference<T> {
    val type: Type
}

abstract class FullTypeReference<T> : TypeReference<T> {
    override val type: Type = javaClass.genericSuperclass.let {
        if (it is ParameterizedType) it.actualTypeArguments[0] else Any::class.java
    }
}

interface InjektFactory {
    fun <R : Any> getInstance(forType: Type): R
    fun <R : Any> getInstance(forType: TypeReference<R>): R = getInstance(forType.type)
    fun <R : Any> getInstanceOrElse(forType: Type, default: R): R =
        runCatching { getInstance<R>(forType) }.getOrDefault(default)
    fun <R : Any> getInstanceOrNull(forType: Type): R? =
        runCatching { getInstance<R>(forType) }.getOrNull()
    fun <R : Any> getKeyedInstance(forType: Type, key: Any): R = getInstance(forType)
}

object InjektScope : InjektFactory {
    private val instances = ConcurrentHashMap<Type, Any>()

    fun <T : Any> registerSingleton(clazz: Class<T>, instance: T) {
        instances[clazz] = instance
    }

    @Suppress("UNCHECKED_CAST")
    override fun <R : Any> getInstance(forType: Type): R {
        return instances[forType] as? R
            ?: throw IllegalStateException("No singleton registered for $forType")
    }

    inline fun <reified T : Any> get(): T = getInstance(T::class.java)
    inline fun <reified T : Any> get(key: Any): T = getKeyedInstance(T::class.java, key)
}

inline fun <reified T : Any> InjektFactory.get(): T = getInstance(T::class.java)
inline fun <reified T : Any> InjektFactory.get(key: Any): T = getKeyedInstance(T::class.java, key)
inline fun <reified T : Any> InjektFactory.getOrNull(): T? = getInstanceOrNull(T::class.java)
