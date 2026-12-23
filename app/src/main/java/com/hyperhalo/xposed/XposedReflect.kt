package com.hyperhalo.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure Java-reflection + libxposed XposedInterface helper utilities.
 * Replaces legacy de.robv.android.xposed.XposedHelpers / XposedBridge without any legacy API calls.
 */
internal object XposedReflect {

    private const val MAX_CACHE_ENTRIES = 512
    private val MISSING_SENTINEL = Any()
    private val NULL_ARG_CLASS: Class<*> = Void::class.java

    private data class FieldCacheKey(val clazz: Class<*>, val fieldName: String)
    private data class MethodCacheKey(
        val clazz: Class<*>,
        val methodName: String,
        val paramTypes: List<Class<*>>
    )
    private data class BestMethodCacheKey(
        val clazz: Class<*>,
        val methodName: String,
        val staticOnly: Boolean,
        val argTypes: List<Class<*>>
    )
    private data class CtorCacheKey(
        val clazz: Class<*>,
        val argTypes: List<Class<*>>
    )

    private val fieldCache = ConcurrentHashMap<FieldCacheKey, Any>()
    private val exactMethodCache = ConcurrentHashMap<MethodCacheKey, Any>()
    private val bestMethodCache = ConcurrentHashMap<BestMethodCacheKey, Any>()
    private val bestCtorCache = ConcurrentHashMap<CtorCacheKey, Any>()

    fun findClass(name: String, classLoader: ClassLoader?): Class<*> =
        Class.forName(name, false, classLoader)

    fun hookAllMethods(
        xposed: XposedInterface,
        clazz: Class<*>,
        methodName: String,
        hooker: XposedInterface.Hooker
    ): List<XposedInterface.HookHandle> {
        val handles = mutableListOf<XposedInterface.HookHandle>()
        for (method in clazz.declaredMethods) {
            if (method.name == methodName && !Modifier.isAbstract(method.modifiers)) {
                handles += xposed.hook(method).intercept(hooker)
            }
        }
        if (handles.isEmpty()) {
            throw NoSuchMethodException("${clazz.name}#$methodName")
        }
        return handles
    }

    fun hookMethod(
        xposed: XposedInterface,
        clazz: Class<*>,
        methodName: String,
        vararg paramTypes: Class<*>,
        hooker: XposedInterface.Hooker
    ): XposedInterface.HookHandle {
        val method = findMethodExact(clazz, methodName, *paramTypes)
        return xposed.hook(method).intercept(hooker)
    }

    fun findMethodExact(clazz: Class<*>, methodName: String, vararg paramTypes: Class<*>): Method {
        val key = MethodCacheKey(clazz, methodName, paramTypes.toList())
        val cached = exactMethodCache[key]
        if (cached != null) {
            if (cached === MISSING_SENTINEL) {
                throw NoSuchMethodException("${clazz.name}#$methodName(${paramTypes.joinToString { it.name }})")
            }
            return cached as Method
        }
        var cur: Class<*>? = clazz
        while (cur != null) {
            runCatching {
                val m = cur.getDeclaredMethod(methodName, *paramTypes)
                m.isAccessible = true
                if (exactMethodCache.size >= MAX_CACHE_ENTRIES) exactMethodCache.clear()
                exactMethodCache[key] = m
                return m
            }
            cur = cur.superclass
        }
        if (exactMethodCache.size >= MAX_CACHE_ENTRIES) exactMethodCache.clear()
        exactMethodCache[key] = MISSING_SENTINEL
        throw NoSuchMethodException("${clazz.name}#$methodName(${paramTypes.joinToString { it.name }})")
    }

    private fun findField(clazz: Class<*>, fieldName: String): Field {
        val key = FieldCacheKey(clazz, fieldName)
        val cached = fieldCache[key]
        if (cached != null) {
            if (cached === MISSING_SENTINEL) {
                throw NoSuchFieldException("${clazz.name}#$fieldName")
            }
            return cached as Field
        }
        var cur: Class<*>? = clazz
        while (cur != null) {
            runCatching {
                val f = cur.getDeclaredField(fieldName)
                f.isAccessible = true
                if (fieldCache.size >= MAX_CACHE_ENTRIES) fieldCache.clear()
                fieldCache[key] = f
                return f
            }
            cur = cur.superclass
        }
        if (fieldCache.size >= MAX_CACHE_ENTRIES) fieldCache.clear()
        fieldCache[key] = MISSING_SENTINEL
        throw NoSuchFieldException("${clazz.name}#$fieldName")
    }

    fun getObjectField(obj: Any, fieldName: String): Any? =
        findField(obj.javaClass, fieldName).get(obj)

    fun setObjectField(obj: Any, fieldName: String, value: Any?) {
        findField(obj.javaClass, fieldName).set(obj, value)
    }

    fun setBooleanField(obj: Any, fieldName: String, value: Boolean) {
        findField(obj.javaClass, fieldName).setBoolean(obj, value)
    }

    fun getIntField(obj: Any, fieldName: String): Int =
        findField(obj.javaClass, fieldName).getInt(obj)

    fun getStaticObjectField(clazz: Class<*>, fieldName: String): Any? =
        findField(clazz, fieldName).get(null)

    fun setStaticObjectField(clazz: Class<*>, fieldName: String, value: Any?) {
        findField(clazz, fieldName).set(null, value)
    }

    fun setStaticBooleanField(clazz: Class<*>, fieldName: String, value: Boolean) {
        findField(clazz, fieldName).setBoolean(null, value)
    }

    fun callMethod(obj: Any, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethod(obj.javaClass, methodName, args, staticOnly = false)
        return method.invoke(obj, *args)
    }

    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethod(clazz, methodName, args, staticOnly = true)
        return method.invoke(null, *args)
    }

    fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        val ctor = findBestConstructor(clazz, args)
        return ctor.newInstance(*args)
    }

    private fun findBestMethod(
        clazz: Class<*>,
        methodName: String,
        args: Array<out Any?>,
        staticOnly: Boolean
    ): Method {
        val argTypes = if (args.isEmpty()) emptyList() else args.map { it?.javaClass ?: NULL_ARG_CLASS }
        val key = BestMethodCacheKey(clazz, methodName, staticOnly, argTypes)
        val cached = bestMethodCache[key]
        if (cached != null) {
            if (cached === MISSING_SENTINEL) throw NoSuchMethodException("${clazz.name}#$methodName")
            return cached as Method
        }
        var cur: Class<*>? = clazz
        while (cur != null) {
            for (m in cur.declaredMethods) {
                if (m.name != methodName) continue
                if (staticOnly && !Modifier.isStatic(m.modifiers)) continue
                if (parametersMatch(m.parameterTypes, args)) {
                    m.isAccessible = true
                    if (bestMethodCache.size >= MAX_CACHE_ENTRIES) bestMethodCache.clear()
                    bestMethodCache[key] = m
                    return m
                }
            }
            cur = cur.superclass
        }
        if (bestMethodCache.size >= MAX_CACHE_ENTRIES) bestMethodCache.clear()
        bestMethodCache[key] = MISSING_SENTINEL
        throw NoSuchMethodException("${clazz.name}#$methodName")
    }

    private fun findBestConstructor(clazz: Class<*>, args: Array<out Any?>): Constructor<*> {
        val argTypes = if (args.isEmpty()) emptyList() else args.map { it?.javaClass ?: NULL_ARG_CLASS }
        val key = CtorCacheKey(clazz, argTypes)
        val cached = bestCtorCache[key]
        if (cached != null) {
            if (cached === MISSING_SENTINEL) throw NoSuchMethodException("${clazz.name}.<init>")
            return cached as Constructor<*>
        }
        for (c in clazz.declaredConstructors) {
            if (parametersMatch(c.parameterTypes, args)) {
                c.isAccessible = true
                if (bestCtorCache.size >= MAX_CACHE_ENTRIES) bestCtorCache.clear()
                bestCtorCache[key] = c
                return c
            }
        }
        if (bestCtorCache.size >= MAX_CACHE_ENTRIES) bestCtorCache.clear()
        bestCtorCache[key] = MISSING_SENTINEL
        throw NoSuchMethodException("${clazz.name}.<init>")
    }

    private fun parametersMatch(paramTypes: Array<Class<*>>, args: Array<out Any?>): Boolean {
        if (paramTypes.size != args.size) return false
        for (i in paramTypes.indices) {
            val expected = paramTypes[i]
            val arg = args[i]
            if (arg == null) {
                if (expected.isPrimitive) return false
                continue
            }
            val actual = arg.javaClass
            if (expected.isAssignableFrom(actual)) continue
            if (expected.isPrimitive && primitiveWrapperOf(expected) == actual) continue
            return false
        }
        return true
    }

    private fun primitiveWrapperOf(primitive: Class<*>): Class<*>? = when (primitive) {
        java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
        java.lang.Integer.TYPE -> java.lang.Integer::class.java
        java.lang.Long.TYPE -> java.lang.Long::class.java
        java.lang.Float.TYPE -> java.lang.Float::class.java
        java.lang.Double.TYPE -> java.lang.Double::class.java
        java.lang.Byte.TYPE -> java.lang.Byte::class.java
        java.lang.Short.TYPE -> java.lang.Short::class.java
        java.lang.Character.TYPE -> java.lang.Character::class.java
        else -> null
    }

    fun logInfo(xposed: XposedInterface?, tag: String, msg: String) {
        if (xposed != null) {
            xposed.log(Log.INFO, tag, msg)
        } else {
            Log.i(tag, msg)
        }
    }

    fun logWarn(xposed: XposedInterface?, tag: String, msg: String) {
        if (xposed != null) {
            xposed.log(Log.WARN, tag, msg)
        } else {
            Log.w(tag, msg)
        }
    }
}
