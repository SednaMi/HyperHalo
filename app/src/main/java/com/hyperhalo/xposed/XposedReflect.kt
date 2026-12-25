package com.hyperhalo.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Pure Java-reflection + libxposed XposedInterface helper utilities.
 * Replaces legacy de.robv.android.xposed.XposedHelpers / XposedBridge without any legacy API calls.
 */
internal object XposedReflect {

    private const val MAX_CLASS_CACHE_ENTRIES = 128
    private val MISSING_SENTINEL = Any()
    private const val NULL_ARG_TYPE_NAME = "<null>"

    private data class MethodSubKey(
        val methodName: String,
        val paramTypeNames: List<String>
    )
    private data class BestMethodSubKey(
        val methodName: String,
        val staticOnly: Boolean,
        val argTypeNames: List<String>
    )

    private class ClassMemberCache {
        val fields = ConcurrentHashMap<String, Any>()
        val exactMethods = ConcurrentHashMap<MethodSubKey, Any>()
        val bestMethods = ConcurrentHashMap<BestMethodSubKey, Any>()
        val bestCtors = ConcurrentHashMap<List<String>, Any>()
    }

    // Weakly-keyed by Class<*> with SoftReference values so strong Field/Method/Constructor ->
    // declaringClass back-references never permanently pin dynamic ClassLoaders (WeChat Tinker, AICR).
    private val classCacheLock = Any()
    private val classCaches = WeakHashMap<Class<*>, java.lang.ref.SoftReference<ClassMemberCache>>()

    private fun cacheFor(clazz: Class<*>): ClassMemberCache = synchronized(classCacheLock) {
        classCaches[clazz]?.get() ?: ClassMemberCache().also {
            classCaches[clazz] = java.lang.ref.SoftReference(it)
        }
    }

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
            if (method.name == methodName &&
                !Modifier.isAbstract(method.modifiers) &&
                !method.isSynthetic &&
                !method.isBridge
            ) {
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
        val exactMethodCache = cacheFor(clazz).exactMethods
        val key = MethodSubKey(methodName, paramTypes.map { it.name })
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
                if (exactMethodCache.size >= MAX_CLASS_CACHE_ENTRIES) exactMethodCache.clear()
                exactMethodCache[key] = m
                return m
            }
            cur = cur.superclass
        }
        if (exactMethodCache.size >= MAX_CLASS_CACHE_ENTRIES) exactMethodCache.clear()
        exactMethodCache[key] = MISSING_SENTINEL
        throw NoSuchMethodException("${clazz.name}#$methodName(${paramTypes.joinToString { it.name }})")
    }

    private fun findField(clazz: Class<*>, fieldName: String): Field {
        val fieldCache = cacheFor(clazz).fields
        val cached = fieldCache[fieldName]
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
                if (fieldCache.size >= MAX_CLASS_CACHE_ENTRIES) fieldCache.clear()
                fieldCache[fieldName] = f
                return f
            }
            cur = cur.superclass
        }
        if (fieldCache.size >= MAX_CLASS_CACHE_ENTRIES) fieldCache.clear()
        fieldCache[fieldName] = MISSING_SENTINEL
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
        val bestMethodCache = cacheFor(clazz).bestMethods
        val argTypeNames = if (args.isEmpty()) emptyList() else args.map { it?.javaClass?.name ?: NULL_ARG_TYPE_NAME }
        val key = BestMethodSubKey(methodName, staticOnly, argTypeNames)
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
                    if (bestMethodCache.size >= MAX_CLASS_CACHE_ENTRIES) bestMethodCache.clear()
                    bestMethodCache[key] = m
                    return m
                }
            }
            cur = cur.superclass
        }
        if (bestMethodCache.size >= MAX_CLASS_CACHE_ENTRIES) bestMethodCache.clear()
        bestMethodCache[key] = MISSING_SENTINEL
        throw NoSuchMethodException("${clazz.name}#$methodName")
    }

    private fun findBestConstructor(clazz: Class<*>, args: Array<out Any?>): Constructor<*> {
        val bestCtorCache = cacheFor(clazz).bestCtors
        val argTypeNames = if (args.isEmpty()) emptyList() else args.map { it?.javaClass?.name ?: NULL_ARG_TYPE_NAME }
        val cached = bestCtorCache[argTypeNames]
        if (cached != null) {
            if (cached === MISSING_SENTINEL) throw NoSuchMethodException("${clazz.name}.<init>")
            return cached as Constructor<*>
        }
        for (c in clazz.declaredConstructors) {
            if (parametersMatch(c.parameterTypes, args)) {
                c.isAccessible = true
                if (bestCtorCache.size >= MAX_CLASS_CACHE_ENTRIES) bestCtorCache.clear()
                bestCtorCache[argTypeNames] = c
                return c
            }
        }
        if (bestCtorCache.size >= MAX_CLASS_CACHE_ENTRIES) bestCtorCache.clear()
        bestCtorCache[argTypeNames] = MISSING_SENTINEL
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
