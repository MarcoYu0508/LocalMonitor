package com.mhy.mobilecam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublishWatchTest {
    @Test
    fun serverRebootIsUnreachableThenNotReadyBeforeRepublish() {
        val watch = PublishWatch()
        watch.observe(PathReport.Reachable(ready = true, bytesReceived = 1_000))

        assertFalse(watch.observe(PathReport.Unreachable))
        assertTrue(watch.observe(PathReport.Reachable(ready = false, bytesReceived = 0)))
    }

    @Test
    fun oneUnreachableSampleDoesNotRepublish() {
        val watch = PublishWatch()
        watch.observe(PathReport.Reachable(ready = true, bytesReceived = 10))
        assertFalse(watch.observe(PathReport.Unreachable))
        assertFalse(
            watch.observe(PathReport.Reachable(ready = true, bytesReceived = 20)),
        )
    }

    @Test
    fun stalledByteCountRepublishesOnTheSecondStall() {
        val watch = PublishWatch()
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 100)))
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 100)))
        assertTrue(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 100)))
    }

    @Test
    fun zeroByteCountIsNotAStall() {
        val watch = PublishWatch()
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 0)))
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 0)))
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 0)))
    }

    @Test
    fun growingByteCountStaysLive() {
        val watch = PublishWatch()
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 100)))
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 200)))
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 350)))
    }

    @Test
    fun resetDropsThePreviousSessionByteCount() {
        val watch = PublishWatch()
        watch.observe(PathReport.Reachable(ready = true, bytesReceived = 2_000_000_000))
        watch.reset()
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 0)))
        assertFalse(watch.observe(PathReport.Reachable(ready = true, bytesReceived = 100)))
    }

    @Test
    fun parsesReadyPathWithoutConfusingReadyTime() {
        val body = """
            {"readyTime":"2026-12-21T08:03:39+08:00","ready":true,"bytesReceived":2331496207}
        """.trimIndent()
        assertEquals(
            PathReport.Reachable(ready = true, bytesReceived = 2_331_496_207),
            parsePathReport(200, body),
        )
    }

    @Test
    fun parsesNotReadyPath() {
        val body = """{"ready":false,"readyTime":null,"bytesReceived":0}"""
        assertEquals(
            PathReport.Reachable(ready = false, bytesReceived = 0),
            parsePathReport(200, body),
        )
    }

    @Test
    fun treatsHttpErrorAndGarbageAsUnreachable() {
        assertEquals(PathReport.Unreachable, parsePathReport(404, """{"ready":false}"""))
        assertEquals(PathReport.Unreachable, parsePathReport(200, "not-json"))
        assertEquals(PathReport.Unreachable, parsePathReport(200, """{"online":true}"""))
    }
}
