package com.brahmadeo.supertonic.tts.ambience

import org.junit.Assert.assertEquals
import org.junit.Test

/** Акустика места: размеченное значение главнее, пустое или незнакомое — по названию места обычными словами. */
class RoomAcousticsTest {
    private val known = setOf("room", "large_room", "hall", "bathroom", "vehicle", "car", "stairwell", "corridor",
        "cave", "tunnel")

    @Test fun theMarkedValueWins() {
        assertEquals("outdoor", RoomAcoustics.of("outdoor", "спальня", known))
        assertEquals("room", RoomAcoustics.of("room", "улица", known))
        assertEquals("large_room", RoomAcoustics.of("Large Room", "двор", known))
        assertEquals("stairwell", RoomAcoustics.of(" stairwell ", "комната", known))
    }

    @Test fun anEmptyValueComesFromThePlaceName() {
        assertEquals("room", RoomAcoustics.of("", "спальня пансиона, ночь", known))
        assertEquals("corridor", RoomAcoustics.of("", "прихожая пансиона, ночь", known))
        assertEquals("stairwell", RoomAcoustics.of("", "лестница доходного дома", known))
        assertEquals("large_room", RoomAcoustics.of("", "гостиная пансиона, ночь", known))
        assertEquals("cave", RoomAcoustics.of("", "подвал пансиона", known))
        assertEquals("bathroom", RoomAcoustics.of("", "ванная комната", known))
        assertEquals("vehicle", RoomAcoustics.of("", "купе поезда", known))
        assertEquals("car", RoomAcoustics.of("", "салон автомобиля", known))
        assertEquals("hall", RoomAcoustics.of("", "собор", known))
        assertEquals("tunnel", RoomAcoustics.of("", "подземный переход", known))
    }

    @Test fun theOpenAirAlwaysWins() {
        assertEquals("outdoor", RoomAcoustics.of("", "улица, ночь, мороз", known))
        assertEquals("outdoor", RoomAcoustics.of("", "привокзальная площадь, вечер", known))
        assertEquals("outdoor", RoomAcoustics.of("", "двор-колодец", known))
        assertEquals("outdoor", RoomAcoustics.of("", "крыльцо и прихожая, ночь", known))
    }

    @Test fun anUnknownWordFallsBackToThePlaceAndThenToDry() {
        assertEquals("room", RoomAcoustics.of("непонятно", "спальня", known))
        assertEquals("outdoor", RoomAcoustics.of("непонятно", "нигде", known))
        assertEquals(null, RoomAcoustics.guess(""))
        assertEquals("outdoor", RoomAcoustics.ofLocation("", "нигде", "", known))
    }

    /** Опись места для генератора — те же понятия, что у базы звуков: церковь и подвал гулкие, улица сухая, а в
     * комнате «distant car» эха не добавляет. */
    @Test fun theEnglishPlaceDescriptionNamesTheRoom() {
        assertEquals("hall", RoomAcoustics.fromSound("Inside an old stone church, long reverb, a distant door"))
        assertEquals("cave", RoomAcoustics.fromSound("Damp cellar, dripping water, low stone vault"))
        assertEquals("room", RoomAcoustics.fromSound("Quiet bedroom room tone, a distant car passing outside"))
        assertEquals("outdoor", RoomAcoustics.fromSound("Night street under open sky, steady cold wind"))
        assertEquals("tunnel", RoomAcoustics.fromSound("Inside a long railway tunnel, echo, dripping"))
        assertEquals(null, RoomAcoustics.fromSound("Something entirely unknown"))
    }

    /** Акустика следует за местом: пока герой в подвале — эхо, вышел на улицу — сухо. */
    @Test fun theRoomFollowsThePlace() {
        assertEquals("cave", RoomAcoustics.ofLocation("", "подвал", "Damp cellar, dripping water", known))
        assertEquals("outdoor", RoomAcoustics.ofLocation("", "улица", "Night street under open sky", known))
    }
}
