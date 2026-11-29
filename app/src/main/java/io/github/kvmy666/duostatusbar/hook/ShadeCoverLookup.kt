package io.github.kvmy666.duostatusbar.hook

import java.lang.reflect.Method

/**
 * R19: the ROM has shipped `onShadeOrQsExpanded` with both boxed Boolean and primitive boolean.
 * Resolve it by name with exactly one Boolean-or-boolean parameter before declaring it absent.
 */
internal object ShadeCoverLookup {
    private const val METHOD = "onShadeOrQsExpanded"
    private val TYPES: List<Class<*>> = listOf(
        java.lang.Boolean::class.java,
        Boolean::class.javaPrimitiveType!!
    )

    fun find(cls: Class<*>): Method? = TYPES.firstNotNullOfOrNull { type -> findInHierarchy(cls, type) }

    private fun findInHierarchy(cls: Class<*>, type: Class<*>): Method? {
        var current: Class<*>? = cls
        while (current != null) {
            try {
                return current.getDeclaredMethod(METHOD, type).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        return null
    }
}
