package com.unciv.logic.commitments

/**
 * RoboVM-compatible hash helper for data classes with [Boolean] properties.
 * MobiVM's `robovm-rt` omits Java 8's `java.lang.Boolean.hashCode(boolean)`, which
 * Kotlin 2.x emits for auto-generated `data class` `hashCode()` methods.
 */
internal fun roboHash(vararg values: Any?): Int {
    var result = 1
    for (v in values) {
        result = 31 * result + when (v) {
            null -> 0
            is Boolean -> if (v) 1231 else 1237
            else -> v.hashCode()
        }
    }
    return result
}
