package com.mhy.mobilecam

/**
 * Decides when a publish the phone still considers live has stopped arriving at MediaMTX.
 *
 * RootEncoder's server check is an ICMP echo to the host. After the machine reboots, ping
 * works again while the old RTSP session is gone, and a read timeout on that socket is
 * ignored, so [com.pedro.common.ConnectChecker.onDisconnect] never runs. This watch reads
 * the path status instead: the host is down, the path is not ready, or `bytesReceived`
 * has stopped increasing.
 *
 * One bad sample does not republish. A single timed-out request must not cut a healthy stream.
 */
internal class PublishWatch(
    private val missesBeforeRepublish: Int = MISSES_BEFORE_REPUBLISH,
) {
    private var misses: Int = 0
    private var lastBytes: Long? = null

    fun reset() {
        misses = 0
        lastBytes = null
    }

    /**
     * @return true when the phone should stop the current RTSP session and open a new one.
     */
    fun observe(report: PathReport): Boolean {
        if (!isUnhealthy(report)) {
            misses = 0
            val bytes = (report as? PathReport.Reachable)?.bytesReceived
            if (bytes != null) {
                lastBytes = bytes
            }
            return false
        }
        misses += 1
        return misses >= missesBeforeRepublish
    }

    private fun isUnhealthy(report: PathReport): Boolean {
        return when (report) {
            PathReport.Unreachable -> true
            is PathReport.Reachable -> !report.ready || bytesStalled(report.bytesReceived)
        }
    }

    /**
     * The first byte count is only a baseline. A later count that does not move, or that
     * went backwards because MediaMTX restarted, means this session is not being recorded.
     */
    private fun bytesStalled(bytes: Long?): Boolean {
        val previous = lastBytes
        // A counter that is still zero has not reported a real total yet.
        // Treating that as a stall republishes a session that is already live.
        if (bytes == null || previous == null || bytes == 0L || previous == 0L) {
            return false
        }
        return bytes <= previous
    }

    private companion object {
        const val MISSES_BEFORE_REPUBLISH = 2
    }
}

internal sealed class PathReport {
    data object Unreachable : PathReport()
    data class Reachable(val ready: Boolean, val bytesReceived: Long?) : PathReport()
}

internal fun parsePathReport(statusCode: Int, body: String): PathReport {
    if (statusCode != 200) {
        return PathReport.Unreachable
    }
    val ready = READY.find(body)?.groupValues?.get(1)?.toBooleanStrictOrNull()
        ?: return PathReport.Unreachable
    val bytes = BYTES.find(body)?.groupValues?.get(1)?.toLongOrNull()
    return PathReport.Reachable(ready, bytes)
}

private val READY = Regex(""""ready"\s*:\s*(true|false)""")
private val BYTES = Regex(""""bytesReceived"\s*:\s*(\d+)""")
