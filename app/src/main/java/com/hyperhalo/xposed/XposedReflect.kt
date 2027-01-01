package com.hyperhalo.xposed

import android.util.Log
import io.github.libxposed.api.XposedInterface
import java.lang.ref.ReferenceQueue
import java.lang.ref.SoftReference
import java.lang.ref.WeakReference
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

    private const val MAX_CLASS_CACHE_ENTRIES = 128
    private const val MAX_CACHED_CLASSES = 512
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

    private class WeakClassKey(
        clazz: Class<*>,
        queue: ReferenceQueue<Class<*>>?
    ) : WeakReference<Class<*>>(clazz, queue) {
        private val hash: Int = System.identityHashCode(clazz)

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is WeakClassKey) return false
            val target = get() ?: return false
            return target === other.get()
        }
    }

    // Lock-free weakly-keyed per-Class cache with SoftReference values (API 31+ safe, no ClassValue)
    // so strong Field/Method/Constructor -> declaringClass back-references never permanently pin
    // dynamic ClassLoaders (WeChat Tinker, CoolApk unpacked loaders, AICR).
    private val classCacheRefQueue = ReferenceQueue<Class<*>>()
    private val classCaches = ConcurrentHashMap<WeakClassKey, SoftReference<ClassMemberCache>>(64)

    private fun purgeClearedClassKeys() {
        while (true) {
            val stale = classCacheRefQueue.poll() ?: break
            classCaches.remove(stale)
        }
    }

    private fun cacheFor(clazz: Class<*>): ClassMemberCache {
        val lookupKey = WeakClassKey(clazz, null)
        classCaches[lookupKey]?.get()?.let { return it }

        purgeClearedClassKeys()
        if (classCaches.size >= MAX_CACHED_CLASSES) {
            classCaches.clear()
        }
        val created = ClassMemberCache()
        val storedKey = WeakClassKey(clazz, classCacheRefQueue)
        val storedRef = SoftReference(created)
        while (true) {
            val prevRef = classCaches.putIfAbsent(storedKey, storedRef)
            if (prevRef == null) return created
            prevRef.get()?.let { return it }
            if (classCaches.replace(storedKey, prevRef, storedRef)) {
                return created
            }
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

    fun findMethodExact(clazz: Class<*>, methodName: String, vararg paramTypes: Class<*>): Method =
        findMethodExactOrNull(clazz, methodName, *paramTypes)
            ?: throw NoSuchMethodException("${clazz.name}#$methodName(${paramTypes.joinToString { it.name }})")

    fun findMethodExactOrNull(clazz: Class<*>, methodName: String, vararg paramTypes: Class<*>): Method? {
        val exactMethodCache = cacheFor(clazz).exactMethods
        val key = MethodSubKey(methodName, paramTypes.map { it.name })
        val cached = exactMethodCache[key]
        if (cached != null) {
            return if (cached === MISSING_SENTINEL) null else cached as Method
        }
        var cur: Class<*>? = clazz
        while (cur != null) {
            for (m in cur.declaredMethods) {
                if (m.name == methodName && m.parameterTypes.contentEquals(paramTypes)) {
                    m.isAccessible = true
                    if (exactMethodCache.size >= MAX_CLASS_CACHE_ENTRIES) exactMethodCache.clear()
                    exactMethodCache[key] = m
                    return m
                }
            }
            cur = cur.superclass
        }
        if (exactMethodCache.size >= MAX_CLASS_CACHE_ENTRIES) exactMethodCache.clear()
        exactMethodCache[key] = MISSING_SENTINEL
        return null
    }

    internal fun findFieldOrNull(clazz: Class<*>, fieldName: String): Field? {
        val fieldCache = cacheFor(clazz).fields
        val cached = fieldCache[fieldName]
        if (cached != null) {
            return if (cached === MISSING_SENTINEL) null else cached as Field
        }
        var cur: Class<*>? = clazz
        while (cur != null) {
            for (f in cur.declaredFields) {
                if (f.name == fieldName) {
                    f.isAccessible = true
                    if (fieldCache.size >= MAX_CLASS_CACHE_ENTRIES) fieldCache.clear()
                    fieldCache[fieldName] = f
                    return f
                }
            }
            cur = cur.superclass
        }
        if (fieldCache.size >= MAX_CLASS_CACHE_ENTRIES) fieldCache.clear()
        fieldCache[fieldName] = MISSING_SENTINEL
        return null
    }

    private fun findField(clazz: Class<*>, fieldName: String): Field =
        findFieldOrNull(clazz, fieldName)
            ?: throw NoSuchFieldException("${clazz.name}#$fieldName")

    fun getObjectField(obj: Any, fieldName: String): Any? =
        findField(obj.javaClass, fieldName).get(obj)

    fun getObjectFieldOrNull(obj: Any, fieldName: String): Any? {
        val field = findFieldOrNull(obj.javaClass, fieldName) ?: return null
        return runCatching { field.get(obj) }.getOrNull()
    }

    fun setObjectField(obj: Any, fieldName: String, value: Any?) {
        findField(obj.javaClass, fieldName).set(obj, value)
    }

    fun setObjectFieldOrNull(obj: Any, fieldName: String, value: Any?): Boolean {
        val field = findFieldOrNull(obj.javaClass, fieldName) ?: return false
        return runCatching {
            field.set(obj, value)
            true
        }.getOrDefault(false)
    }

    fun setBooleanField(obj: Any, fieldName: String, value: Boolean) {
        findField(obj.javaClass, fieldName).setBoolean(obj, value)
    }

    fun getIntField(obj: Any, fieldName: String): Int =
        findField(obj.javaClass, fieldName).getInt(obj)

    fun getIntFieldOrNull(obj: Any, fieldName: String): Int? {
        val field = findFieldOrNull(obj.javaClass, fieldName) ?: return null
        return runCatching {
            if (field.type == Integer.TYPE) {
                field.getInt(obj)
            } else {
                (field.get(obj) as? Number)?.toInt()
            }
        }.getOrNull()
    }

    fun getStaticObjectField(clazz: Class<*>, fieldName: String): Any? =
        findField(clazz, fieldName).get(null)

    fun getStaticObjectFieldOrNull(clazz: Class<*>, fieldName: String): Any? {
        val field = findFieldOrNull(clazz, fieldName) ?: return null
        return runCatching { field.get(null) }.getOrNull()
    }

    fun setStaticObjectField(clazz: Class<*>, fieldName: String, value: Any?) {
        findField(clazz, fieldName).set(null, value)
    }

    fun setStaticObjectFieldOrNull(clazz: Class<*>, fieldName: String, value: Any?): Boolean {
        val field = findFieldOrNull(clazz, fieldName) ?: return false
        return runCatching {
            field.set(null, value)
            true
        }.getOrDefault(false)
    }

    fun setStaticBooleanField(clazz: Class<*>, fieldName: String, value: Boolean) {
        findField(clazz, fieldName).setBoolean(null, value)
    }

    fun callMethod(obj: Any, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethod(obj.javaClass, methodName, args, staticOnly = false)
        return method.invoke(obj, *args)
    }

    fun callMethodOrNull(obj: Any, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethodOrNull(obj.javaClass, methodName, args, staticOnly = false) ?: return null
        return runCatching { method.invoke(obj, *args) }.getOrNull()
    }

    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethod(clazz, methodName, args, staticOnly = true)
        return method.invoke(null, *args)
    }

    fun callStaticMethodOrNull(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethodOrNull(clazz, methodName, args, staticOnly = true) ?: return null
        return runCatching { method.invoke(null, *args) }.getOrNull()
    }

    fun newInstance(clazz: Class<*>, vararg args: Any?): Any {
        val ctor = findBestConstructor(clazz, args)
        return ctor.newInstance(*args)
    }

    private fun findBestMethodOrNull(
        clazz: Class<*>,
        methodName: String,
        args: Array<out Any?>,
        staticOnly: Boolean
    ): Method? {
        val bestMethodCache = cacheFor(clazz).bestMethods
        val argTypeNames = if (args.isEmpty()) emptyList() else args.map { it?.javaClass?.name ?: NULL_ARG_TYPE_NAME }
        val key = BestMethodSubKey(methodName, staticOnly, argTypeNames)
        val cached = bestMethodCache[key]
        if (cached != null) {
            return if (cached === MISSING_SENTINEL) null else cached as Method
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
        return null
    }

    private fun findBestMethod(
        clazz: Class<*>,
        methodName: String,
        args: Array<out Any?>,
        staticOnly: Boolean
    ): Method =
        findBestMethodOrNull(clazz, methodName, args, staticOnly)
            ?: throw NoSuchMethodException("${clazz.name}#$methodName")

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
        Boolean::class.javaPrimitiveType -> Boolean::class.javaObjectType
        Int::class.javaPrimitiveType -> Int::class.javaObjectType
        Long::class.javaPrimitiveType -> Long::class.javaObjectType
        Float::class.javaPrimitiveType -> Float::class.javaObjectType
        Double::class.javaPrimitiveType -> Double::class.javaObjectType
        Byte::class.javaPrimitiveType -> Byte::class.javaObjectType
        Short::class.javaPrimitiveType -> Short::class.javaObjectType
        Char::class.javaPrimitiveType -> Char::class.javaObjectType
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
