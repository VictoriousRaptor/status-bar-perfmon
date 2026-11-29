package com.burning.statusbarperfmon.xposed

import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight cached reflection helpers replacing legacy XposedHelpers for libxposed API 102.
 */
object ReflectUtils {

    private val ABSENT = Any()

    private data class FieldKey(
        val cls: Class<*>,
        val name: String,
    )

    private class ExactMethodKey(
        val cls: Class<*>,
        val name: String,
        val paramTypes: Array<out Class<*>>,
    ) {
        private val hash: Int = computeHash()

        private fun computeHash(): Int {
            var h = 31 * cls.hashCode() + name.hashCode()
            for (p in paramTypes) {
                h = 31 * h + p.hashCode()
            }
            return h
        }

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ExactMethodKey) return false
            return cls == other.cls && name == other.name && paramTypes.contentEquals(other.paramTypes)
        }
    }

    private class InvokeMethodKey(
        val cls: Class<*>,
        val name: String,
        val argClasses: Array<Class<*>?>,
    ) {
        private val hash: Int = computeHash()

        private fun computeHash(): Int {
            var h = 31 * cls.hashCode() + name.hashCode()
            for (c in argClasses) {
                h = 31 * h + (c?.hashCode() ?: 0)
            }
            return h
        }

        override fun hashCode(): Int = hash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is InvokeMethodKey) return false
            return cls == other.cls && name == other.name && argClasses.contentEquals(other.argClasses)
        }
    }

    private val fieldCache = ConcurrentHashMap<FieldKey, Any>()
    private val exactMethodCache = ConcurrentHashMap<ExactMethodKey, Any>()
    private val invokeMethodCache = ConcurrentHashMap<InvokeMethodKey, Any>()

    fun findClassOrNull(name: String, classLoader: ClassLoader): Class<*>? {
        return try {
            Class.forName(name, false, classLoader)
        } catch (_: Throwable) {
            null
        }
    }

    fun findMethodOrNull(
        cls: Class<*>,
        name: String,
        vararg paramTypes: Class<*>,
    ): Method? {
        val key = ExactMethodKey(cls, name, paramTypes)
        val cached = exactMethodCache[key]
        if (cached != null) {
            return cached as? Method
        }

        var found: Method? = null
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            try {
                found = current.getDeclaredMethod(name, *paramTypes).apply {
                    isAccessible = true
                }
                break
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        exactMethodCache.putIfAbsent(key, found ?: ABSENT)
        return found
    }

    fun findFieldOrNull(cls: Class<*>, fieldName: String): Field? {
        val key = FieldKey(cls, fieldName)
        val cached = fieldCache[key]
        if (cached != null) {
            return cached as? Field
        }

        var found: Field? = null
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            try {
                found = current.getDeclaredField(fieldName).apply {
                    isAccessible = true
                }
                break
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        fieldCache.putIfAbsent(key, found ?: ABSENT)
        return found
    }

    fun getFieldValue(target: Any, fieldName: String): Any? {
        val field = findFieldOrNull(target.javaClass, fieldName) ?: return null
        return try {
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    fun getBooleanField(target: Any, cachedField: Field?, fallbackName: String): Boolean {
        val field = cachedField ?: findFieldOrNull(target.javaClass, fallbackName) ?: return false
        return try {
            field.getBoolean(target)
        } catch (_: Throwable) {
            false
        }
    }

    fun getIntField(target: Any, cachedField: Field?, fallbackName: String, defaultValue: Int = 0): Int {
        val field = cachedField ?: findFieldOrNull(target.javaClass, fallbackName) ?: return defaultValue
        return try {
            field.getInt(target)
        } catch (_: Throwable) {
            defaultValue
        }
    }

    fun invokeMethod(target: Any, methodName: String, vararg args: Any?): Any? {
        val method = findMatchingMethodCached(target.javaClass, methodName, args)
            ?: throw NoSuchMethodException("${target.javaClass.name}.$methodName(${args.size} args)")
        return method.invoke(target, *args)
    }

    private fun findMatchingMethodCached(cls: Class<*>, name: String, args: Array<out Any?>): Method? {
        val argClasses = arrayOfNulls<Class<*>?>(args.size)
        for (i in args.indices) {
            argClasses[i] = args[i]?.javaClass
        }
        val key = InvokeMethodKey(cls, name, argClasses)
        val cached = invokeMethodCache[key]
        if (cached != null) {
            return cached as? Method
        }
        val found = findMatchingMethod(cls, name, args)
        invokeMethodCache.putIfAbsent(key, found ?: ABSENT)
        return found
    }

    private fun findMatchingMethod(cls: Class<*>, name: String, args: Array<out Any?>): Method? {
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.name != name) continue
                val paramTypes = method.parameterTypes
                if (paramTypes.size != args.size) continue
                if (argsMatch(paramTypes, args)) {
                    method.isAccessible = true
                    return method
                }
            }
            current = current.superclass
        }
        return null
    }

    private fun argsMatch(paramTypes: Array<Class<*>>, args: Array<out Any?>): Boolean {
        for (i in paramTypes.indices) {
            val expected = paramTypes[i]
            val arg = args[i]
            if (arg == null) {
                if (expected.isPrimitive) return false
                continue
            }
            val actual = arg.javaClass
            if (!wrapPrimitive(expected).isAssignableFrom(actual)) {
                return false
            }
        }
        return true
    }

    private fun wrapPrimitive(cls: Class<*>): Class<*> {
        if (!cls.isPrimitive) return cls
        return when (cls) {
            java.lang.Boolean.TYPE -> java.lang.Boolean::class.java
            java.lang.Byte.TYPE -> java.lang.Byte::class.java
            java.lang.Short.TYPE -> java.lang.Short::class.java
            java.lang.Character.TYPE -> java.lang.Character::class.java
            java.lang.Integer.TYPE -> java.lang.Integer::class.java
            java.lang.Long.TYPE -> java.lang.Long::class.java
            java.lang.Float.TYPE -> java.lang.Float::class.java
            java.lang.Double.TYPE -> java.lang.Double::class.java
            else -> cls
        }
    }
}
