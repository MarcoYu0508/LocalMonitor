package com.mhy.mobilecam

/**
 * Builds the RTSP publish URL for MediaMTX.
 *
 * The host is the LAN address of the MediaMTX machine. User and password are
 * percent-encoded so reserved characters cannot change the URL structure.
 */
object StreamEndpoint {
    const val DEFAULT_HOST: String = ""
    const val DEFAULT_PATH: String = "phone"
    const val DEFAULT_USER: String = "publisher"
    const val RTSP_PORT: Int = 8554
    const val API_PORT: Int = 9997

    private const val HEX: String = "0123456789ABCDEF"

    fun build(host: String, path: String, user: String, password: String): String {
        val cleanHost = host.trim()
        val cleanPath = path.trim().trim('/')
        require(cleanHost.isNotEmpty()) { "host is empty" }
        require(!cleanHost.contains('/') && !cleanHost.contains('@') && !cleanHost.contains(' ')) {
            "host must be an address without a path"
        }
        require(cleanPath.isNotEmpty() && !cleanPath.contains('/')) { "path must be a single segment" }
        val auth = if (user.isNotEmpty()) {
            "${encode(user)}:${encode(password)}@"
        } else {
            ""
        }
        return "rtsp://$auth$cleanHost:$RTSP_PORT/$cleanPath"
    }

    /**
     * MediaMTX path status. The publish watch uses it to see whether this session is
     * still being received. Cleartext is allowed because the viewer and this API are LAN HTTP.
     */
    fun pathStatusUrl(host: String, path: String): String {
        val cleanHost = host.trim()
        val cleanPath = path.trim().trim('/')
        require(cleanHost.isNotEmpty()) { "host is empty" }
        require(!cleanHost.contains('/') && !cleanHost.contains('@') && !cleanHost.contains(' ')) {
            "host must be an address without a path"
        }
        require(cleanPath.isNotEmpty() && !cleanPath.contains('/')) { "path must be a single segment" }
        return "http://$cleanHost:$API_PORT/v3/paths/get/$cleanPath"
    }

    private fun encode(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val out = StringBuilder(bytes.size * 3)
        for (byte in bytes) {
            val unsigned = byte.toInt() and 0xFF
            val ch = unsigned.toChar()
            val unreserved = ch.isLetterOrDigit() || ch == '-' || ch == '.' || ch == '_' || ch == '~'
            if (unreserved) {
                out.append(ch)
            } else {
                out.append('%')
                out.append(HEX[unsigned ushr 4])
                out.append(HEX[unsigned and 0x0F])
            }
        }
        return out.toString()
    }
}
