package com.brahmadeo.supertonic.tts.privatepart

/**
 * Маркер приватной части: показывает, что каталог private/kotlin действительно попал в сборку.
 * Ничего не делает и нигде не вызывается — только для проверки линка.
 */
object PrivatePart {
    const val VERSION = "private-link-1"
    fun present(): Boolean = true
}
