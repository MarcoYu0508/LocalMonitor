package com.mhy.mobilecam

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.pedro.common.AudioCodec
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.gl.render.filters.`object`.TextFilterRender
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.library.rtsp.RtspCamera2
import com.pedro.library.view.OpenGlView
import com.pedro.rtsp.rtsp.Protocol
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Foreground camera publisher.
 *
 * Ownership: this service owns the [RtspCamera2] instance, the microphone capture, the
 * partial wake lock, and the Wi-Fi lock. The activity only attaches or detaches the preview
 * surface. Callbacks from RootEncoder arrive on the main thread. Retries are posted to the
 * same main [Handler], so start and stop never run concurrently with each other.
 *
 * Screen-off: when the activity surface is destroyed, the encoder switches to a background
 * GL target and keeps publishing. The partial wake lock is refreshed every few hours so a
 * multi-hour stream is not cut by the wake-lock timeout. The Wi-Fi lock keeps the radio
 * awake so a server reboot is visible to the publish watch.
 *
 * Server reboot: RootEncoder treats the host as alive when it answers an ICMP echo. After
 * the machine reboots, ping works again while the old RTSP session is gone, and the library
 * never reports a disconnect. The publish watch reads the MediaMTX path API and opens a new
 * session when this publish is no longer arriving.
 */
class CameraService : Service(), ConnectChecker {
    interface StatusListener {
        fun onStatus(text: String)
        fun onBitrate(bps: Long)
        fun onRunningChanged(running: Boolean)
    }

    inner class LocalBinder : Binder() {
        fun service(): CameraService = this@CameraService
    }

    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private val settings by lazy { StreamSettings(this) }
    private val publishWatch = PublishWatch()
    private val probeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MobileCamPublishWatch").apply { isDaemon = true }
    }

    private var camera: RtspCamera2? = null
    private var preview: OpenGlView? = null
    private var listener: StatusListener? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var endpoint: String = ""
    private var userStopped: Boolean = false
    private var suppressCallbacks: Boolean = false
    private var retryAttempt: Int = 0
    private var retryPosted: Boolean = false
    private var clockFilter: TextFilterRender? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var sessionConfirmed: Boolean = false
    private var watchGeneration: Int = 0
    private var restarting: Boolean = false
    private var swallowStaleDisconnect: Boolean = false

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        preview = pendingPreview
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startInForeground(getString(R.string.status_preparing))
        } catch (error: SecurityException) {
            Log.e(TAG, "foreground start rejected", error)
            settings.streamingDesired = false
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                stopStreaming()
            }
            else -> {
                if (intent == null && !settings.streamingDesired) {
                    stopStreaming()
                } else {
                    userStopped = false
                    settings.streamingDesired = true
                    startPublishing()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        userStopped = true
        sessionConfirmed = false
        watchGeneration += 1
        restarting = false
        swallowStaleDisconnect = false
        handler.removeCallbacksAndMessages(null)
        probeExecutor.shutdownNow()
        releaseEncoder()
        releaseWakeLock()
        releaseWifiLock()
        listener = null
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    fun setListener(statusListener: StatusListener?) {
        listener = statusListener
        if (statusListener != null) {
            statusListener.onRunningChanged(settings.streamingDesired && !userStopped)
        }
    }

    fun isRunning(): Boolean = settings.streamingDesired && !userStopped

    /**
     * Attaches the activity preview. Safe to call before the encoder exists.
     * Called from the surface callback, which is the main thread.
     */
    fun attachPreview(view: OpenGlView) {
        preview = view
        pendingPreview = view
        camera?.replaceView(view)
        camera?.let { reattachClock(it) }
    }

    /**
     * Drops the activity surface and keeps encoding on a background target.
     */
    fun detachPreview() {
        preview = null
        if (pendingPreview != null) {
            pendingPreview = null
        }
        camera?.replaceView(this)
        camera?.let { reattachClock(it) }
    }

    private fun startPublishing() {
        try {
            endpoint = StreamEndpoint.build(
                settings.host,
                settings.path,
                settings.user,
                settings.password,
            )
        } catch (error: IllegalArgumentException) {
            publishStatus(getString(R.string.status_bad_settings))
            settings.streamingDesired = false
            stopStreaming()
            return
        }
        acquireWakeLock()
        acquireWifiLock()
        retryAttempt = 0
        retryPosted = false
        val keepWatch = sessionConfirmed && camera?.isStreaming == true
        watchGeneration += 1
        handler.removeCallbacksAndMessages(null)
        scheduleWakeRefresh()
        beginStream()
        startClock()
        if (keepWatch) {
            handler.postDelayed(watchTick, WATCH_PERIOD_MS)
        }
    }

    private fun beginStream() {
        if (userStopped || !settings.streamingDesired) {
            return
        }
        ensureCamera()
        val encoder = camera ?: return
        if (encoder.isStreaming) {
            return
        }
        val quality = settings.quality
        val rotation = settings.rotationDegrees
        // Do not pass AVCProfileConstrainedBaseline. On this Android 7 phone that
        // profile is advertised as H.264 level 1, and the browser connects without
        // ever drawing a frame. Width, height, fps, bitrate is the order that
        // actually produces frames on RootEncoder 2.8.2 here.
        Log.i(TAG, "prepare video ${quality.width}x${quality.height} fps=$FPS bitrate=${quality.bitrateBps}")
        val prepared = encoder.prepareVideo(
            quality.width,
            quality.height,
            FPS,
            quality.bitrateBps,
            IFRAME_INTERVAL_SEC,
            rotation,
        )
        if (!prepared) {
            publishStatus(getString(R.string.status_encoder_failed))
            scheduleRetry()
            return
        }
        val audioReady = try {
            encoder.prepareAudio(AUDIO_BITRATE_BPS, AUDIO_SAMPLE_RATE_HZ, AUDIO_STEREO)
        } catch (error: IllegalArgumentException) {
            Log.e(TAG, "prepareAudio rejected", error)
            false
        } catch (error: SecurityException) {
            Log.e(TAG, "microphone permission missing", error)
            false
        }
        if (!audioReady) {
            publishStatus(getString(R.string.status_audio_failed))
            scheduleRetry()
            return
        }
        // Select the back camera before the encoder opens it. Calling startPreview here
        // would open the camera before the codec surface exists.
        if (encoder.cameraFacing == CameraHelper.Facing.FRONT) {
            try {
                encoder.switchCamera()
            } catch (error: Exception) {
                Log.w(TAG, "switch to back camera failed", error)
            }
        }
        try {
            encoder.startStream(endpoint)
            publishStatus(getString(R.string.status_connecting))
        } catch (error: RuntimeException) {
            Log.e(TAG, "startStream failed", error)
            publishStatus(getString(R.string.status_connect_failed, error.message ?: ""))
            scheduleRetry()
        }
    }

    private fun ensureCamera() {
        if (camera != null) {
            return
        }
        val view = preview
        val encoder = if (view != null) {
            RtspCamera2(view, this)
        } else {
            RtspCamera2(this, this)
        }
        encoder.setVideoCodec(VideoCodec.H264)
        encoder.setAudioCodec(AudioCodec.AAC)
        encoder.streamClient.setProtocol(Protocol.TCP)
        encoder.streamClient.setReTries(0)
        // ICMP echo only. A rebooted host answers it while the RTSP session is already dead,
        // so the publish watch is what opens the next session.
        encoder.streamClient.setCheckServerAlive(true)
        camera = encoder
        reattachClock(encoder)
    }

    private fun stopStreaming() {
        userStopped = true
        settings.streamingDesired = false
        sessionConfirmed = false
        watchGeneration += 1
        restarting = false
        swallowStaleDisconnect = false
        handler.removeCallbacksAndMessages(null)
        retryPosted = false
        releaseEncoder()
        releaseWakeLock()
        releaseWifiLock()
        listener?.onRunningChanged(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseEncoder() {
        val encoder = camera ?: return
        suppressCallbacks = true
        try {
            if (encoder.isStreaming) {
                encoder.stopStream()
            }
            encoder.stopPreview()
            encoder.stopCamera()
        } catch (error: RuntimeException) {
            Log.w(TAG, "release encoder", error)
        } finally {
            suppressCallbacks = false
            camera = null
            clockFilter = null
        }
    }

    /**
     * Burns the phone's local time into the encoded frames, so the live view and the
     * recording both show it. replaceView() swaps the GL target and drops filters, so
     * this must run again after every swap. Scale is a percentage of the frame.
     */
    private fun reattachClock(encoder: RtspCamera2) {
        val filter = TextFilterRender()
        encoder.glInterface.addFilter(filter)
        filter.setText(currentTimestamp(), CLOCK_TEXT_SIZE, Color.WHITE, CLOCK_BACKGROUND)
        filter.setScale(CLOCK_SCALE_X, CLOCK_SCALE_Y)
        filter.setPosition(TranslateTo.BOTTOM_LEFT)
        clockFilter = filter
    }

    private fun startClock() {
        handler.removeCallbacks(clockTick)
        handler.post(clockTick)
    }

    private val clockTick = object : Runnable {
        override fun run() {
            if (userStopped || !settings.streamingDesired) {
                return
            }
            val filter = clockFilter
            if (filter != null) {
                try {
                    filter.setText(currentTimestamp(), CLOCK_TEXT_SIZE, Color.WHITE, CLOCK_BACKGROUND)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "timestamp update failed", error)
                }
            }
            handler.postDelayed(this, CLOCK_PERIOD_MS)
        }
    }

    private fun currentTimestamp(): String {
        val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        return " $formatted "
    }

    private fun scheduleRetry() {
        if (userStopped || retryPosted) {
            return
        }
        retryPosted = true
        val shift = retryAttempt.coerceAtMost(MAX_BACKOFF_SHIFT)
        val delayMs = (BASE_RETRY_MS shl shift).coerceAtMost(MAX_RETRY_MS)
        retryAttempt += 1
        val seconds = (delayMs / 1000L).toInt().coerceAtLeast(1)
        publishStatus(getString(R.string.status_retry, seconds))
        handler.postDelayed({
            retryPosted = false
            if (!userStopped && settings.streamingDesired) {
                restartPublisher()
            }
        }, delayMs)
    }

    /**
     * stopStream() only starts the library disconnect. That work finishes later on another
     * thread and then calls [onDisconnect]. Opening the next session before that returns
     * lets the old close tear the new session down and retry forever.
     * [onDisconnect] starts the next session. If the half-open socket never completes the
     * close, [restartTimeout] starts it anyway and one stale disconnect is ignored.
     */
    private fun restartPublisher() {
        val encoder = camera
        if (encoder == null || !encoder.isStreaming) {
            beginStream()
            return
        }
        restarting = true
        try {
            encoder.stopStream()
        } catch (error: RuntimeException) {
            Log.w(TAG, "stop before retry", error)
            restarting = false
            beginStream()
            return
        }
        handler.postDelayed(restartTimeout, RESTART_SETTLE_MS)
    }

    private val restartTimeout = Runnable {
        if (!restarting || userStopped || !settings.streamingDesired) {
            return@Runnable
        }
        Log.w(TAG, "old session did not disconnect, opening a new one")
        restarting = false
        swallowStaleDisconnect = true
        beginStream()
    }

    private fun publishStatus(text: String) {
        listener?.onStatus(text)
        listener?.onRunningChanged(settings.streamingDesired && !userStopped)
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun startInForeground(text: String) {
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // A microphone capture that continues with the screen off must be declared
            // on the foreground service. Camera alone is not enough at this targetSdk.
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CameraService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(R.string.action_stop), stopIntent)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
        manager.createNotificationChannel(channel)
    }

    private fun acquireWakeLock() {
        val existing = wakeLock
        if (existing != null && existing.isHeld) {
            return
        }
        val power = getSystemService(PowerManager::class.java)
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MobileCam:stream")
        lock.setReferenceCounted(false)
        lock.acquire(WAKE_TIMEOUT_MS)
        wakeLock = lock
    }

    private fun scheduleWakeRefresh() {
        handler.postDelayed({
            if (!userStopped && settings.streamingDesired) {
                wakeLock?.acquire(WAKE_TIMEOUT_MS)
                scheduleWakeRefresh()
            }
        }, WAKE_REFRESH_MS)
    }

    private fun releaseWakeLock() {
        val lock = wakeLock
        if (lock != null && lock.isHeld) {
            lock.release()
        }
        wakeLock = null
    }

    /**
     * A partial wake lock keeps the CPU running. The Wi-Fi radio can still sleep, and then
     * the TCP close from a server reboot never reaches this process. Hold the radio for the
     * whole publish so the path probe can run with the screen off.
     */
    @Suppress("DEPRECATION") // WIFI_MODE_FULL_HIGH_PERF is the pre-29 constant; Q and above use LOW_LATENCY.
    private fun acquireWifiLock() {
        val existing = wifiLock
        if (existing != null && existing.isHeld) {
            return
        }
        val wifi = applicationContext.getSystemService(WifiManager::class.java) ?: return
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        try {
            val lock = wifi.createWifiLock(mode, "MobileCam:stream")
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
        } catch (error: SecurityException) {
            Log.w(TAG, "wifi lock rejected", error)
        } catch (error: UnsupportedOperationException) {
            Log.w(TAG, "wifi lock rejected", error)
        }
    }

    private fun releaseWifiLock() {
        val lock = wifiLock
        if (lock != null && lock.isHeld) {
            lock.release()
        }
        wifiLock = null
    }

    private fun noteSessionLive() {
        sessionConfirmed = true
        publishWatch.reset()
        watchGeneration += 1
        handler.removeCallbacks(watchTick)
        handler.postDelayed(watchTick, WATCH_PERIOD_MS)
    }

    private fun noteSessionLost() {
        sessionConfirmed = false
        watchGeneration += 1
        handler.removeCallbacks(watchTick)
    }

    /**
     * Runs on the main thread. The HTTP read is posted to [probeExecutor] so a slow or
     * rebooting server cannot block the encoder callbacks. A result from an older
     * generation is dropped: stop, retry, and a new successful publish all bump it.
     */
    private val watchTick: Runnable = object : Runnable {
        override fun run() {
            if (userStopped || !settings.streamingDesired || !sessionConfirmed) {
                return
            }
            if (retryPosted) {
                handler.postDelayed(this, WATCH_PERIOD_MS)
                return
            }
            val generation = watchGeneration
            val host = settings.host
            val path = settings.path
            try {
                probeExecutor.execute {
                    val report = fetchPathReport(host, path)
                    handler.post {
                        if (generation != watchGeneration || userStopped || !sessionConfirmed) {
                            return@post
                        }
                        if (publishWatch.observe(report)) {
                            Log.w(TAG, "publish is not arriving ($report), opening a new session")
                            noteSessionLost()
                            scheduleRetry()
                            return@post
                        }
                        handler.postDelayed(watchTick, WATCH_PERIOD_MS)
                    }
                }
            } catch (error: RejectedExecutionException) {
                Log.w(TAG, "path probe rejected", error)
            }
        }
    }

    private fun fetchPathReport(host: String, path: String): PathReport {
        val url = try {
            StreamEndpoint.pathStatusUrl(host, path)
        } catch (error: IllegalArgumentException) {
            Log.w(TAG, "path probe url rejected", error)
            return PathReport.Unreachable
        }
        val connection = URL(url).openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = PROBE_TIMEOUT_MS
            connection.readTimeout = PROBE_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            parsePathReport(code, body)
        } catch (error: IOException) {
            PathReport.Unreachable
        } finally {
            connection.disconnect()
        }
    }

    override fun onConnectionStarted(url: String) {
        if (suppressCallbacks || userStopped) {
            return
        }
        publishStatus(getString(R.string.status_connecting))
    }

    override fun onConnectionSuccess() {
        if (suppressCallbacks || userStopped) {
            return
        }
        retryAttempt = 0
        retryPosted = false
        noteSessionLive()
        publishStatus(getString(R.string.status_live))
        Log.i(TAG, "publishing")
    }

    override fun onConnectionFailed(reason: String) {
        if (suppressCallbacks || userStopped || restarting) {
            return
        }
        Log.w(TAG, "connection failed: $reason")
        noteSessionLost()
        publishStatus(getString(R.string.status_connect_failed, reason))
        scheduleRetry()
    }

    override fun onDisconnect() {
        if (userStopped) {
            return
        }
        if (restarting) {
            restarting = false
            handler.removeCallbacks(restartTimeout)
            noteSessionLost()
            if (settings.streamingDesired) {
                beginStream()
            }
            return
        }
        if (swallowStaleDisconnect) {
            swallowStaleDisconnect = false
            Log.w(TAG, "ignored disconnect from the session just replaced")
            return
        }
        if (suppressCallbacks) {
            return
        }
        Log.w(TAG, "disconnected")
        noteSessionLost()
        publishStatus(getString(R.string.status_disconnected))
        scheduleRetry()
    }

    override fun onAuthError() {
        if (suppressCallbacks || userStopped) {
            return
        }
        noteSessionLost()
        publishStatus(getString(R.string.status_auth_failed))
        scheduleRetry()
    }

    override fun onAuthSuccess() {
        if (suppressCallbacks || userStopped) {
            return
        }
        publishStatus(getString(R.string.status_auth_ok))
    }

    override fun onNewBitrate(bitrate: Long) {
        if (suppressCallbacks || userStopped) {
            return
        }
        listener?.onBitrate(bitrate)
    }

    companion object {
        const val ACTION_STOP = "com.mhy.mobilecam.STOP"
        private const val TAG = "MobileCam"
        private const val CHANNEL_ID = "mobilecam.stream"
        private const val NOTIFICATION_ID = 41
        private const val FPS = 20
        private const val IFRAME_INTERVAL_SEC = 2
        private const val AUDIO_SAMPLE_RATE_HZ = 44100
        private const val AUDIO_BITRATE_BPS = 64 * 1024
        private const val AUDIO_STEREO = false
        private const val BASE_RETRY_MS = 1_000L
        private const val MAX_RETRY_MS = 30_000L
        private const val MAX_BACKOFF_SHIFT = 5
        private const val WAKE_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val WAKE_REFRESH_MS = 5L * 60L * 60L * 1000L
        private const val CLOCK_TEXT_SIZE = 32f
        private const val CLOCK_SCALE_X = 38f
        private const val CLOCK_SCALE_Y = 8f
        private const val CLOCK_PERIOD_MS = 1_000L
        private const val CLOCK_BACKGROUND = 0xAA000000.toInt()
        private const val WATCH_PERIOD_MS = 15_000L
        private const val PROBE_TIMEOUT_MS = 3_000
        private const val RESTART_SETTLE_MS = 2_000L

        @Volatile
        private var instance: CameraService? = null

        @Volatile
        private var pendingPreview: OpenGlView? = null

        fun attachPreview(view: OpenGlView) {
            pendingPreview = view
            instance?.attachPreview(view)
        }

        fun detachPreview() {
            pendingPreview = null
            instance?.detachPreview()
        }

        fun isServiceRunning(): Boolean = instance?.isRunning() == true

        fun start(context: Context) {
            val intent = Intent(context, CameraService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
