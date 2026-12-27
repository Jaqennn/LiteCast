package io.github.jqssun.airplay.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HeardPositionTest {
    @Test fun placesTheSoundInTheTrack() {
        assertEquals(61_500L, heardMs(1_000_000L + 44_100L * 615 / 10, 1_000_000L, 242_000))
        assertEquals(242_000L, heardMs(44_100L * 243, 0, 242_000))
    }

    @Test fun survivesTheSampleTimeWrappingAround() {
        assertEquals(3_000L, heardMs(88_200, 0xFFFFFFFFL - 44_099, 242_000))
    }

    @Test fun ignoresTimesFromAnotherTimeline() {
        assertNull(heardMs(-1, 0, 242_000))
        assertNull(heardMs(44_100, -1, 242_000))
        assertNull(heardMs(44_100L * 900, 0, 242_000))
        assertNull(heardMs(44_100, 0, 0))
    }
}
