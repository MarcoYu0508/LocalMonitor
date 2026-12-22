package com.mhy.mobilecam

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.Surface
import android.view.SurfaceHolder
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.textfield.TextInputEditText
import com.pedro.encoder.input.video.CameraHelper
import com.pedro.library.view.OpenGlView

/**
 * Preview and settings. The camera and the socket live in [CameraService], so leaving
 * this screen or turning the display off does not stop the publish.
 */
class MainActivity : AppCompatActivity(), CameraService.StatusListener {
    private lateinit var settings: StreamSettings
    private lateinit var preview: OpenGlView
    private lateinit var statusText: TextView
    private lateinit var bitrateText: TextView
    private lateinit var hostInput: TextInputEditText
    private lateinit var pathInput: TextInputEditText
    private lateinit var userInput: TextInputEditText
    private lateinit var passwordInput: TextInputEditText
    private lateinit var qualityToggle: MaterialButtonToggleGroup
    private lateinit var streamButton: MaterialButton
    private lateinit var batteryText: TextView
    private lateinit var batteryButton: MaterialButton

    private var cameraService: CameraService? = null
    private var bound: Boolean = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { granted ->
        val cameraDenied = granted[Manifest.permission.CAMERA] == false
        val microphoneDenied = granted[Manifest.permission.RECORD_AUDIO] == false
        when {
            cameraDenied -> statusText.text = getString(R.string.status_need_camera)
            microphoneDenied -> statusText.text = getString(R.string.status_need_microphone)
            else -> startPublishing()
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as CameraService.LocalBinder
            cameraService = binder.service()
            cameraService?.setListener(this@MainActivity)
            renderRunning(cameraService?.isRunning() == true)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            cameraService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        settings = StreamSettings(this)
        bindViews()
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        loadForm()
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = Unit

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                CameraService.attachPreview(preview)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                CameraService.detachPreview()
            }
        })
        streamButton.setOnClickListener { onStreamButton() }
        batteryButton.setOnClickListener { requestIgnoreBatteryOptimizations() }
    }

    override fun onStart() {
        super.onStart()
        if (settings.streamingDesired && !CameraService.isServiceRunning() && canCapture()) {
            CameraService.start(this)
        }
        bindService(Intent(this, CameraService::class.java), connection, Context.BIND_AUTO_CREATE)
        bound = true
        refreshBatteryState()
    }

    override fun onStop() {
        cameraService?.setListener(null)
        if (bound) {
            unbindService(connection)
            bound = false
        }
        cameraService = null
        super.onStop()
    }

    override fun onStatus(text: String) {
        statusText.text = text
    }

    override fun onBitrate(bps: Long) {
        val mbps = bps / 1_000_000.0
        bitrateText.text = getString(R.string.bitrate_value, mbps)
    }

    override fun onRunningChanged(running: Boolean) {
        renderRunning(running)
    }

    private fun bindViews() {
        preview = findViewById(R.id.preview)
        statusText = findViewById(R.id.statusText)
        bitrateText = findViewById(R.id.bitrateText)
        hostInput = findViewById(R.id.hostInput)
        pathInput = findViewById(R.id.pathInput)
        userInput = findViewById(R.id.userInput)
        passwordInput = findViewById(R.id.passwordInput)
        qualityToggle = findViewById(R.id.qualityToggle)
        streamButton = findViewById(R.id.streamButton)
        batteryText = findViewById(R.id.batteryText)
        batteryButton = findViewById(R.id.batteryButton)
    }

    private fun loadForm() {
        hostInput.setText(settings.host)
        pathInput.setText(settings.path)
        userInput.setText(settings.user)
        passwordInput.setText(settings.password)
        val qualityId = if (settings.quality == StreamSettings.Quality.P1080) {
            R.id.quality1080
        } else {
            R.id.quality720
        }
        qualityToggle.check(qualityId)
    }

    private fun onStreamButton() {
        if (cameraService?.isRunning() == true) {
            stopPublishing()
        } else {
            val missing = permissionsNeeded()
            if (missing.isEmpty()) {
                startPublishing()
            } else {
                permissionLauncher.launch(missing)
            }
        }
    }

    private fun startPublishing() {
        if (!saveForm()) {
            statusText.text = getString(R.string.status_bad_settings)
            return
        }
        lockCurrentOrientation()
        settings.rotationDegrees = CameraHelper.getCameraOrientation(this)
        CameraService.start(this)
        renderRunning(true)
        statusText.text = getString(R.string.status_preparing)
    }

    private fun stopPublishing() {
        startService(Intent(this, CameraService::class.java).setAction(CameraService.ACTION_STOP))
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        renderRunning(false)
        statusText.text = getString(R.string.status_idle)
        bitrateText.text = getString(R.string.bitrate_idle)
    }

    private fun saveForm(): Boolean {
        val host = hostInput.text?.toString()?.trim().orEmpty()
        val path = pathInput.text?.toString()?.trim().orEmpty()
        val user = userInput.text?.toString()?.trim().orEmpty()
        val password = passwordInput.text?.toString().orEmpty()
        if (host.isEmpty() || path.isEmpty() || user.isEmpty()) {
            return false
        }
        return try {
            StreamEndpoint.build(host, path, user, password)
            settings.host = host
            settings.path = path
            settings.user = user
            settings.password = password
            settings.quality = if (qualityToggle.checkedButtonId == R.id.quality1080) {
                StreamSettings.Quality.P1080
            } else {
                StreamSettings.Quality.P720
            }
            true
        } catch (error: IllegalArgumentException) {
            false
        }
    }

    private fun renderRunning(running: Boolean) {
        streamButton.text = getString(if (running) R.string.action_stop else R.string.action_start)
        hostInput.isEnabled = !running
        pathInput.isEnabled = !running
        userInput.isEnabled = !running
        passwordInput.isEnabled = !running
        qualityToggle.isEnabled = !running
        if (running) {
            lockCurrentOrientation()
        }
    }

    private fun lockCurrentOrientation() {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        requestedOrientation = when (rotation) {
            Surface.ROTATION_90 -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            Surface.ROTATION_270 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
            Surface.ROTATION_180 -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
    }

    private fun canCapture(): Boolean {
        val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val microphoneGranted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return cameraGranted && microphoneGranted
    }

    private fun permissionsNeeded(): Array<String> {
        val needed = ArrayList<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return needed.toTypedArray()
    }

    private fun refreshBatteryState() {
        val power = getSystemService(PowerManager::class.java)
        val ignoring = power.isIgnoringBatteryOptimizations(packageName)
        batteryText.text = getString(if (ignoring) R.string.battery_allowed else R.string.battery_hint)
        batteryButton.isEnabled = !ignoring
    }

    private fun requestIgnoreBatteryOptimizations() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        startActivity(intent)
    }
}
