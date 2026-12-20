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
import android.media.MediaCodecInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.pedro.common.ConnectChecker
import com.pedro.common.VideoCodec
import com.pedro.encoder.input.gl.render.filters.`object`.TextFilterRender
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.encoder.utils.gl.TranslateTo
import com.pedro.library.rtsp.RtspCamera2
import com.pedro.library.view.OpenGlView
import com.pedro.rtsp.rtsp.Protocol
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground camera publisher.
 *
 * Ownership: this service owns the [RtspCamera2] instance and the partial wake lock.
 * The activity only attaches or detaches the preview surface. Callbacks from RootEncoder
 * arrive on the main thread. Retries are posted to the same main [Handler], so start and
 * stop never run concurrently with each other.
 *
 * Screen-off: when the activity surface is destroyed, the encoder switches to a background
 * GL target and keeps publishing. The partial wake lock is refreshed every few hours so a
 * multi-hour stream is not cut by the wake-lock timeout.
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

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        instance = this
        createChannel()
        preview = pendingPreview
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground(getString(R.string.status_preparing))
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
        handler.removeCallbacksAndMessages(null)
        releaseEncoder()
        releaseWakeLock()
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
        retryAttempt = 0
        retryPosted = false
        handler.removeCallbacksAndMessages(null)
        scheduleWakeRefresh()
        beginStream()
        startClock()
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
        // Safari's WebRTC decoder accepts Constrained Baseline. The device
        // default is often High, which Chrome plays and iPhone leaves black.
        var prepared = encoder.prepareVideo(
            quality.width,
            quality.height,
            FPS,
            quality.bitrateBps,
            IFRAME_INTERVAL_SEC,
            rotation,
            MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline,
            -1,
        )
        if (!prepared) {
            Log.w(TAG, "constrained baseline unsupported, using the encoder default profile")
            prepared = encoder.prepareVideo(
                quality.width,
                quality.height,
                FPS,
                quality.bitrateBps,
                IFRAME_INTERVAL_SEC,
                rotation,
            )
        }
        if (!prepared) {
            publishStatus(getString(R.string.status_encoder_failed))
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
        encoder.streamClient.setOnlyVideo(true)
        encoder.streamClient.setProtocol(Protocol.TCP)
        encoder.streamClient.setReTries(0)
        encoder.streamClient.setCheckServerAlive(true)
        camera = encoder
        reattachClock(encoder)
    }

    private fun stopStreaming() {
        userStopped = true
        settings.streamingDesired = false
        handler.removeCallbacksAndMessages(null)
        retryPosted = false
        releaseEncoder()
        releaseWakeLock()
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
                val encoder = camera
                if (encoder != null && encoder.isStreaming) {
                    suppressCallbacks = true
                    try {
                        encoder.stopStream()
                    } catch (error: RuntimeException) {
                        Log.w(TAG, "stop before retry", error)
                    } finally {
                        suppressCallbacks = false
                    }
                }
                beginStream()
            }
        }, delayMs)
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
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA,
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
        publishStatus(getString(R.string.status_live))
        Log.i(TAG, "publishing")
    }

    override fun onConnectionFailed(reason: String) {
        if (suppressCallbacks || userStopped) {
            return
        }
        Log.w(TAG, "connection failed: $reason")
        publishStatus(getString(R.string.status_connect_failed, reason))
        scheduleRetry()
    }

    override fun onDisconnect() {
        if (suppressCallbacks || userStopped) {
            return
        }
        Log.w(TAG, "disconnected")
        publishStatus(getString(R.string.status_disconnected))
        scheduleRetry()
    }

    override fun onAuthError() {
        if (suppressCallbacks || userStopped) {
            return
        }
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
