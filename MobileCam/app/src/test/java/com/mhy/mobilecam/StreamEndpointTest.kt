package com.mhy.mobilecam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class StreamEndpointTest {
    @Test
    fun buildsDefaultLanUrl() {
        assertEquals(
            "rtsp://publisher:secret@192.0.2.10:8554/phone",
            StreamEndpoint.build("192.0.2.10", "phone", "publisher", "secret"),
        )
    }

    @Test
    fun trimsPathSlashesAndEncodesReservedCharacters() {
        assertEquals(
            "rtsp://pub%3Alisher:a%2Fb@192.0.2.10:8554/phone",
            StreamEndpoint.build(" 192.0.2.10 ", "/phone/", "pub:lisher", "a/b"),
        )
    }

    @Test
    fun buildsPathStatusUrl() {
        assertEquals(
            "http://192.0.2.10:9997/v3/paths/get/phone",
            StreamEndpoint.pathStatusUrl(" 192.0.2.10 ", "/phone/"),
        )
    }

    @Test
    fun rejectsHostThatWouldChangeTheUrl() {
        assertThrows(IllegalArgumentException::class.java) {
            StreamEndpoint.build("192.0.2.10/extra", "phone", "publisher", "pw")
        }
    }
}
