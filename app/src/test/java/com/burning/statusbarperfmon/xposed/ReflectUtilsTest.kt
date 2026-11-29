package com.burning.statusbarperfmon.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ReflectUtilsTest {

    private open class BaseTarget {
        @Suppress("unused")
        private var baseFlag: Boolean = true

        @Suppress("unused")
        private fun greet(name: String, count: Int): String = "$name#$count"
    }

    private class ChildTarget : BaseTarget() {
        @Suppress("unused")
        private var childInt: Int = 42
    }

    @Test
    fun fieldLookup_resolvesSuperclassAndCachesResult() {
        val target = ChildTarget()
        val f1 = ReflectUtils.findFieldOrNull(ChildTarget::class.java, "baseFlag")
        val f2 = ReflectUtils.findFieldOrNull(ChildTarget::class.java, "baseFlag")
        assertNotNull(f1)
        assertSame(f1, f2)
        assertEquals(true, ReflectUtils.getBooleanField(target, f1, "baseFlag"))
        assertEquals(42, ReflectUtils.getIntField(target, null, "childInt"))

        assertNull(ReflectUtils.findFieldOrNull(ChildTarget::class.java, "nonExistentField"))
        assertNull(ReflectUtils.findFieldOrNull(ChildTarget::class.java, "nonExistentField"))
    }

    @Test
    fun methodLookupAndInvoke_cachesAndHandlesPrimitives() {
        val target = ChildTarget()
        val m1 = ReflectUtils.findMethodOrNull(
            ChildTarget::class.java,
            "greet",
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )
        val m2 = ReflectUtils.findMethodOrNull(
            ChildTarget::class.java,
            "greet",
            String::class.java,
            Int::class.javaPrimitiveType!!,
        )
        assertNotNull(m1)
        assertSame(m1, m2)
        assertEquals("hi#3", ReflectUtils.invokeMethod(target, "greet", "hi", 3))
    }

    @Test(expected = NoSuchMethodException::class)
    fun invokeMethod_missingMethod_throwsNoSuchMethodException() {
        ReflectUtils.invokeMethod(ChildTarget(), "missingMethod", 1)
    }
}
