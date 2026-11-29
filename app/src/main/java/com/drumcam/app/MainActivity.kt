package com.drumcam.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

class MainActivity : ComponentActivity() {

    private lateinit var camera: CameraController
    private var server: WebServer? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private val ui = Handler(Looper.getMainLooper())
    private var started = false
    private var dimmed = false

    private lateinit var addrText: TextView
    private lateinit var statusText: TextView
    private lateinit var infoText: TextView
    private lateinit var dimButton: Button

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
            if (res[Manifest.permission.CAMERA] == true) {
                startAll()
            } else {
                statusText.text = "Izin kamera dibutuhkan.\nBuka Setelan > Aplikasi > DrumCam > Izin."
            }
        }

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (started) camera.updateRotation(currentRotation())
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            refreshUi()
            ui.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        camera = CameraController(this, this)

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) startAll() else permLauncher.launch(missing.toTypedArray())
    }

    private fun buildUi() {
        val outer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        fun label(sizeSp: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
            textSize = sizeSp
            setTextColor(color)
            gravity = Gravity.CENTER
            if (bold) typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(8), 0, dp(8))
        }

        val title = label(16f, Color.GRAY).apply { text = "DrumCam — buka di Chrome Redmi:" }
        addrText = label(30f, Color.WHITE, bold = true).apply { text = "…" }
        statusText = label(26f, Color.LTGRAY, bold = true).apply { text = "Menyiapkan kamera…" }
        infoText = label(15f, Color.GRAY)
        dimButton = Button(this).apply {
            text = "Redupkan layar"
            setOnClickListener { toggleDim() }
        }

        col.addView(title)
        col.addView(addrText)
        col.addView(statusText)
        col.addView(infoText)
        col.addView(dimButton, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(24) })

        outer.addView(col, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        setContentView(outer)
    }

    private fun startAll() {
        if (started) return
        started = true
        camera.start(currentRotation())
        try {
            server = WebServer(PORT, assets, camera).also { it.start() }
        } catch (e: Exception) {
            statusText.text = "Server gagal jalan: ${e.message}"
        }
        val wm = applicationContext.getSystemService(WifiManager::class.java)
        wifiLock = wm?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "DrumCam")?.apply {
            setReferenceCounted(false)
            acquire()
        }
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, ui)
        ui.post(tick)
    }

    private fun refreshUi() {
        val ips = localIps()
        addrText.text = if (ips.isEmpty()) "Belum terhubung Wi-Fi"
        else ips.joinToString("\n") { "http://$it:$PORT" }

        if (camera.isRecording) {
            val s = camera.elapsedSeconds()
            statusText.text = String.format("● REC  %02d:%02d", s / 60, s % 60)
            statusText.setTextColor(Color.rgb(255, 59, 48))
        } else {
            statusText.text = "Siap"
            statusText.setTextColor(Color.LTGRAY)
        }
        val q = if (camera.quality == "UHD") "4K" else "1080p"
        val msg = camera.lastError ?: camera.lastSaved ?: ""
        infoText.text = "Kualitas: $q 30fps\n$msg"
    }

    private fun toggleDim() {
        dimmed = !dimmed
        window.attributes = window.attributes.apply {
            screenBrightness = if (dimmed) 0.01f
            else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
        dimButton.text = if (dimmed) "Terangkan layar" else "Redupkan layar"
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (started) camera.updateRotation(currentRotation())
    }

    override fun onDestroy() {
        ui.removeCallbacks(tick)
        if (started) {
            getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        }
        server?.stop()
        camera.release()
        wifiLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun currentRotation(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }

    private fun localIps(): List<String> = try {
        Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { Collections.list(it.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    } catch (_: Exception) {
        emptyList()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val PORT = 8080
    }
}
