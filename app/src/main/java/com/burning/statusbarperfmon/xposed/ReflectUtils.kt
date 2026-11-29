package com.burning.statusbarperfmon.xposed

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Lightweight reflection helpers replacing legacy XposedHelpers for libxposed API 102.
 */
object ReflectUtils {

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
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredMethod(name, *paramTypes).apply {
                    isAccessible = true
                }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }

    fun getFieldValue(target: Any, fieldName: String): Any? {
        val field = findFieldOrNull(target.javaClass, fieldName) ?: return null
        return try {
            field.get(target)
        } catch (_: Throwable) {
            null
        }
    }

    fun invokeMethod(target: Any, methodName: String, vararg args: Any?): Any? {
        val method = findMatchingMethod(target.javaClass, methodName, args)
            ?: throw NoSuchMethodException("${target.javaClass.name}.$methodName(${args.size} args)")
        return method.invoke(target, *args)
    }

    private fun findFieldOrNull(cls: Class<*>, fieldName: String): Field? {
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredField(fieldName).apply {
                    isAccessible = true
                }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        return null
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
