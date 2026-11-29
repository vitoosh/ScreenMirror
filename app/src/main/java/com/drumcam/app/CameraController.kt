package com.drumcam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class CameraController(private val ctx: Context, private val owner: LifecycleOwner) {

    private val main = Handler(Looper.getMainLooper())
    private val analysisExecutor = Executors.newSingleThreadExecutor()

    private var provider: ProcessCameraProvider? = null
    @Volatile private var camera: Camera? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var analysis: ImageAnalysis? = null
    private var recording: Recording? = null
    private var recordingName: String = ""

    @Volatile var quality: String = "FHD"; private set
    @Volatile var isRecording = false; private set
    @Volatile private var elapsedNanos = 0L
    @Volatile var lastError: String? = null; private set
    @Volatile var lastSaved: String? = null; private set
    @Volatile private var rotation = Surface.ROTATION_0
    @Volatile private var previewAvailable = true

    // --- frame preview (MJPEG) ---
    val streamClients = AtomicInteger(0)
    private val frameLock = ReentrantLock()
    private val frameCond = frameLock.newCondition()
    private var latestJpeg: ByteArray? = null
    private var frameSeq = 0L
    private var lastFrameAt = 0L

    /** Jalankan [block] di main thread dan tunggu hasilnya. */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: Result<T>? = null
        main.post {
            result = runCatching(block)
            latch.countDown()
        }
        if (!latch.await(5, TimeUnit.SECONDS)) throw IllegalStateException("Main thread timeout")
        return result!!.getOrThrow()
    }

    fun start(initialRotation: Int) {
        rotation = initialRotation
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            try {
                provider = future.get()
                bind()
            } catch (e: Exception) {
                Log.e(TAG, "Camera provider gagal", e)
                lastError = "Kamera gagal dibuka: ${e.message}"
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    /** Harus dipanggil di main thread. */
    private fun bind() {
        val p = provider ?: return
        val q = if (quality == "UHD") Quality.UHD else Quality.FHD
        val selector = QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))

        // Coba: video + preview 960x540 -> video + preview 640x360 -> video saja.
        val attempts = listOf(Size(960, 540), Size(640, 360), null)
        for (previewSize in attempts) {
            val recorder = Recorder.Builder().setQualitySelector(selector).build()
            val vc = VideoCapture.Builder(recorder).setTargetRotation(rotation).build()
            val ia = previewSize?.let { buildAnalysis(it) }
            try {
                p.unbindAll()
                camera = if (ia != null) {
                    p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, vc, ia)
                } else {
                    p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, vc)
                }
                videoCapture = vc
                analysis = ia
                previewAvailable = ia != null
                if (ia == null) lastError = "Preview nonaktif di mode ini (device menolak kombinasi stream)"
                Log.i(TAG, "Bound quality=$quality preview=$previewSize")
                return
            } catch (e: Exception) {
                Log.w(TAG, "Bind gagal (preview=$previewSize): ${e.message}")
            }
        }
        videoCapture = null
        analysis = null
        camera = null
        lastError = "Kamera gagal di-bind"
    }

    private fun buildAnalysis(size: Size): ImageAnalysis {
        val rs = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
        val ia = ImageAnalysis.Builder()
            .setResolutionSelector(rs)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setOutputImageRotationEnabled(true)
            .setTargetRotation(rotation)
            .build()
        ia.setAnalyzer(analysisExecutor) { img -> handleFrame(img) }
        return ia
    }

    private fun handleFrame(img: ImageProxy) {
        try {
            if (streamClients.get() == 0) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < FRAME_INTERVAL_MS) return
            lastFrameAt = now
            val jpeg = YuvJpeg.toJpeg(img, JPEG_QUALITY)
            frameLock.withLock {
                latestJpeg = jpeg
                frameSeq++
                frameCond.signalAll()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Encode frame gagal: ${e.message}")
        } finally {
            img.close()
        }
    }

    /** Tunggu frame yang lebih baru dari [afterSeq]. Null kalau timeout. */
    fun awaitFrame(afterSeq: Long, timeoutMs: Long): Pair<Long, ByteArray>? = frameLock.withLock {
        var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (frameSeq <= afterSeq || latestJpeg == null) {
            if (remaining <= 0) return null
            remaining = frameCond.awaitNanos(remaining)
        }
        Pair(frameSeq, latestJpeg!!)
    }

    fun updateRotation(r: Int) {
        if (r == rotation) return
        rotation = r
        main.post {
            analysis?.targetRotation = r
            // Saat merekam, perubahan ini baru berlaku untuk rekaman berikutnya.
            videoCapture?.targetRotation = r
        }
    }

    /** @return pesan error, atau null kalau sukses. */
    @SuppressLint("MissingPermission")
    fun startRecording(): String? = onMain {
        if (recording != null || isRecording) return@onMain "Sudah merekam"
        val vc = videoCapture ?: return@onMain "Kamera belum siap"

        val name = "DrumCam_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/DrumCam")
        }
        val opts = MediaStoreOutputOptions
            .Builder(ctx.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values)
            .build()

        vc.targetRotation = rotation
        var pending = vc.output.prepareRecording(ctx, opts)
        val hasMic = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (hasMic) pending = pending.withAudioEnabled()

        lastError = if (hasMic) null else "Izin mikrofon belum diberikan, rekaman tanpa audio"
        lastSaved = null
        elapsedNanos = 0L
        recordingName = name
        try {
            recording = pending.start(ContextCompat.getMainExecutor(ctx)) { ev -> onRecordEvent(ev) }
            null
        } catch (e: Exception) {
            recording = null
            "Gagal mulai rekam: ${e.message}"
        }
    }

    fun stopRecording(): String? = onMain {
        val r = recording ?: return@onMain "Tidak sedang merekam"
        r.stop()
        null
    }

    private fun onRecordEvent(ev: VideoRecordEvent) {
        when (ev) {
            is VideoRecordEvent.Start -> {
                isRecording = true
                elapsedNanos = 0L
            }
            is VideoRecordEvent.Status -> {
                elapsedNanos = ev.recordingStats.recordedDurationNanos
            }
            is VideoRecordEvent.Finalize -> {
                isRecording = false
                recording = null
                val savedUri = ev.outputResults.outputUri
                val saved = savedUri != Uri.EMPTY
                if (ev.hasError()) {
                    val reason = errorText(ev.error)
                    if (saved) {
                        lastSaved = "Tersimpan: Movies/DrumCam/$recordingName.mp4"
                        lastError = "Rekaman berhenti: $reason"
                    } else {
                        lastError = "Rekaman gagal: $reason"
                    }
                } else {
                    lastSaved = "Tersimpan: Movies/DrumCam/$recordingName.mp4"
                }
                Log.i(TAG, "Finalize error=${ev.error} uri=$savedUri")
            }
            else -> Unit
        }
    }

    private fun errorText(code: Int): String = when (code) {
        VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE -> "memori penuh"
        VideoRecordEvent.Finalize.ERROR_SOURCE_INACTIVE -> "kamera berhenti (app ditutup/layar mati?)"
        VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA -> "tidak ada data terekam"
        VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED -> "encoder gagal"
        else -> "kode $code"
    }

    fun setQuality(q: String?): String? {
        if (q != "FHD" && q != "UHD") return "Kualitas tidak dikenal"
        if (isRecording || onMain { recording != null }) return "Stop rekaman dulu sebelum ganti kualitas"
        if (q == quality) return null
        quality = q
        lastError = null
        onMain { bind() }
        return null
    }

    fun setZoom(r: Float?): String? {
        if (r == null) return "Zoom tidak valid"
        return onMain {
            val cam = camera ?: return@onMain "Kamera belum siap"
            val zs = cam.cameraInfo.zoomState.value
            val min = zs?.minZoomRatio ?: 1f
            val max = zs?.maxZoomRatio ?: 1f
            cam.cameraControl.setZoomRatio(r.coerceIn(min, max))
            null
        }
    }

    fun statusJson(): String {
        val zs = camera?.cameraInfo?.zoomState?.value
        return JSONObject().apply {
            put("recording", isRecording)
            put("elapsed", TimeUnit.NANOSECONDS.toSeconds(elapsedNanos))
            put("quality", quality)
            put("zoom", (zs?.zoomRatio ?: 1f).toDouble())
            put("minZoom", (zs?.minZoomRatio ?: 1f).toDouble())
            put("maxZoom", (zs?.maxZoomRatio ?: 1f).toDouble())
            put("preview", previewAvailable)
            put("error", lastError ?: JSONObject.NULL)
            put("saved", lastSaved ?: JSONObject.NULL)
        }.toString()
    }

    fun elapsedSeconds(): Long = TimeUnit.NANOSECONDS.toSeconds(elapsedNanos)

    fun release() {
        try {
            recording?.stop()
            recording = null
            provider?.unbindAll()
        } catch (_: Exception) {
        }
        analysisExecutor.shutdown()
    }

    companion object {
        private const val TAG = "DrumCam"
        private const val FRAME_INTERVAL_MS = 66L  // ~15 fps
        private const val JPEG_QUALITY = 60
    }
}
