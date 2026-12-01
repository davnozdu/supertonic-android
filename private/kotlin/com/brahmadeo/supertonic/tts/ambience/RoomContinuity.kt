package com.brahmadeo.supertonic.tts.ambience

/** Держит ли акустику для кусков, которых нет в индексе сцен. Правило консервативное: эхо продолжают только те
 * куски, что идут сразу за найденным местом (короткая реплика «— Да.» внутри подвала остаётся с эхом), но после
 * [maxMisses] подряд неопознанных кусков место считается потерянным и голос звучит сухо — так лучше, чем читать
 * улицу с эхом подвала. Явно чужая сцена (Outside) сбрасывает сразу. */
class RoomContinuity<T>(private val maxMisses: Int = 3) {
    private var room: T? = null
    private var misses = 0

    /** Кусок попал в известное место: запоминаем его акустику ([room] может быть пустым — например, улица). */
    @Synchronized fun at(room: T?): T? {
        this.room = room
        misses = 0
        return room
    }

    /** Место известно и оно не входит в размеченные сцены (явно снаружи): сухо, без наследования. */
    @Synchronized fun outside(): T? {
        room = null
        misses = 0
        return null
    }

    /** Место неизвестно: коротко продолжаем предыдущее, дальше — сухо. */
    @Synchronized fun unknown(): T? {
        val held = room ?: return null
        if (misses >= maxMisses) {
            room = null
            return null
        }
        misses++
        return held
    }

    @Synchronized fun reset() {
        room = null
        misses = 0
    }
}
