package dev.kukerjain.siagamesh.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.util.Log
import android.util.Size
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.BarcodeFormat
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import dev.kukerjain.siagamesh.R
import dev.kukerjain.siagamesh.group.GroupInvite

/**
 * Pemindai QR undangan dengan camera2 + ZXing. Hanya QR yang diawali [GroupInvite.PREFIX]
 * yang diterima; QR lain diabaikan. Terkunci portrait supaya pratinjau tidak perlu diputar manual.
 */
class QrScanActivity : Activity(), SurfaceHolder.Callback {

    private lateinit var container: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var message: TextView
    private lateinit var grantButton: Button

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSize: Size? = null

    private var surfaceReady = false
    private var resumed = false
    private var opening = false
    @Volatile
    private var finished = false
    private var askedOnce = false
    private var lastDecodeAt = 0L

    private val qrReader = QRCodeReader()
    private val hints = mapOf(
        DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        DecodeHintType.TRY_HARDER to true,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_qr_scan)
        findViewById<View>(R.id.root).applySystemBarPadding()
        container = findViewById(R.id.preview_container)
        surfaceView = findViewById(R.id.preview)
        message = findViewById(R.id.scan_message)
        grantButton = findViewById(R.id.scan_grant)
        surfaceView.holder.addCallback(this)
        findViewById<View>(R.id.scan_cancel).setOnClickListener { finish() }
        grantButton.setOnClickListener { onGrantClicked() }
        askedOnce = savedInstanceState?.getBoolean(STATE_ASKED) ?: false
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ASKED, askedOnce)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        thread = HandlerThread("qr-scan").also { it.start(); handler = Handler(it.looper) }
        if (hasCameraPermission()) {
            showHint()
            openCameraIfReady()
        } else if (!askedOnce) {
            askedOnce = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        } else {
            showDenied()
        }
    }

    override fun onPause() {
        resumed = false
        closeCamera()
        thread?.quitSafely()
        thread = null
        handler = null
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA) return
        if (hasCameraPermission()) {
            showHint()
            openCameraIfReady()
        } else {
            showDenied()
        }
    }

    // ---- izin ----

    private fun hasCameraPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun showHint() {
        message.setText(R.string.scan_hint)
        grantButton.visibility = View.GONE
    }

    private fun showDenied() {
        val blocked = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        message.setText(if (blocked) R.string.scan_denied_settings else R.string.scan_denied)
        grantButton.setText(if (blocked) R.string.scan_open_settings else R.string.scan_grant)
        grantButton.visibility = View.VISIBLE
    }

    private fun onGrantClicked() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA)
        } else {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        }
    }

    // ---- surface ----

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        openCameraIfReady()
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        closeCamera()
    }

    // ---- kamera ----

    @SuppressLint("MissingPermission")
    private fun openCameraIfReady() {
        val h = handler ?: return
        if (!resumed || !surfaceReady || !hasCameraPermission() || camera != null || opening || finished) return
        val manager = getSystemService(CameraManager::class.java)
        try {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return fail()
            val size = chooseSize(manager.getCameraCharacteristics(id)) ?: return fail()
            previewSize = size
            fitPreview(size)
            opening = true
            manager.openCamera(id, cameraCallback, h)
        } catch (e: CameraAccessException) {
            Log.w(TAG, "openCamera", e); opening = false; fail()
        } catch (e: SecurityException) {
            Log.w(TAG, "openCamera", e); opening = false; showDenied()
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "openCamera", e); opening = false; fail()
        }
    }

    /** Ukuran 4:3 terbesar ≤ 1280 lebar yang didukung preview dan analisis; kalau tak ada, yang terdekat. */
    private fun chooseSize(c: CameraCharacteristics): Size? {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val preview = map.getOutputSizes(SurfaceHolder::class.java)?.toSet() ?: return null
        val common = map.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it in preview } ?: return null
        val capped = common.filter { it.width <= MAX_WIDTH }.ifEmpty { common }
        val ratio = capped.filter { it.width * 3 == it.height * 4 }
        return (ratio.ifEmpty { capped }).maxByOrNull { it.width * it.height }
    }

    /** Muat pratinjau (sensor landscape, layar portrait) ke kontainer tanpa terdistorsi. */
    private fun fitPreview(size: Size) {
        container.post {
            val aspect = size.height.toFloat() / size.width // portrait: lebar/tinggi
            var w = container.width
            var h = (w / aspect).toInt()
            if (h > container.height) { h = container.height; w = (h * aspect).toInt() }
            surfaceView.layoutParams = FrameLayout.LayoutParams(w, h, android.view.Gravity.CENTER)
        }
    }

    private val cameraCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(device: CameraDevice) {
            opening = false
            if (!resumed || !surfaceReady) { device.close(); return }
            camera = device
            startSession(device)
        }

        override fun onDisconnected(device: CameraDevice) {
            opening = false
            device.close()
            if (camera === device) camera = null
        }

        override fun onError(device: CameraDevice, error: Int) {
            Log.w(TAG, "Kamera error $error")
            opening = false
            device.close()
            if (camera === device) camera = null
            runOnUiThread { fail() }
        }
    }

    @Suppress("DEPRECATION")
    private fun startSession(device: CameraDevice) {
        val size = previewSize ?: return
        val h = handler ?: return
        try {
            val imageReader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            imageReader.setOnImageAvailableListener({ r -> onFrame(r) }, h)
            reader = imageReader
            val previewSurface = surfaceView.holder.surface
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                addTarget(imageReader.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build()
            device.createCaptureSession(
                listOf(previewSurface, imageReader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        if (camera !== device) { s.close(); return }
                        session = s
                        try {
                            s.setRepeatingRequest(request, null, h)
                        } catch (e: CameraAccessException) {
                            Log.w(TAG, "setRepeatingRequest", e); runOnUiThread { fail() }
                        } catch (e: IllegalStateException) {
                            Log.w(TAG, "setRepeatingRequest", e) // sesi sudah ditutup
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        Log.w(TAG, "Konfigurasi sesi gagal")
                        runOnUiThread { fail() }
                    }
                },
                h,
            )
        } catch (e: CameraAccessException) {
            Log.w(TAG, "startSession", e); runOnUiThread { fail() }
        } catch (e: IllegalStateException) {
            Log.w(TAG, "startSession", e)
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (e: RuntimeException) { Log.w(TAG, "session.close", e) }
        session = null
        try { camera?.close() } catch (e: RuntimeException) { Log.w(TAG, "camera.close", e) }
        camera = null
        try { reader?.close() } catch (e: RuntimeException) { Log.w(TAG, "reader.close", e) }
        reader = null
        opening = false
    }

    private fun fail() {
        message.setText(R.string.scan_no_camera)
        grantButton.visibility = View.GONE
    }

    // ---- decode ----

    private fun onFrame(r: ImageReader) {
        val image = try { r.acquireLatestImage() } catch (e: IllegalStateException) { null } ?: return
        try {
            val now = System.currentTimeMillis()
            if (finished || now - lastDecodeAt < DECODE_INTERVAL_MS) return
            lastDecodeAt = now
            val text = decode(image) ?: return
            if (!text.startsWith(GroupInvite.PREFIX)) return // bukan QR SiagaMesh, terus memindai
            runOnUiThread {
                if (finished) return@runOnUiThread
                finished = true
                setResult(RESULT_OK, Intent().putExtra(EXTRA_TEXT, text))
                finish()
            }
        } finally {
            image.close()
        }
    }

    private fun decode(image: Image): String? {
        val plane = image.planes[0] // Y = kecerahan, cukup untuk QR
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val w = image.width
        val h = image.height
        val data = ByteArray(buffer.remaining()).also(buffer::get)
        if (data.size < (h - 1) * rowStride + w) return null
        val source = PlanarYUVLuminanceSource(data, rowStride, h, 0, 0, w, h, false)
        return try {
            qrReader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (e: ReaderException) {
            null // tidak ada QR di frame ini
        } finally {
            qrReader.reset()
        }
    }

    companion object {
        const val EXTRA_TEXT = "text"
        private const val TAG = "QrScan"
        private const val REQUEST_CAMERA = 30
        private const val STATE_ASKED = "asked_once"
        private const val MAX_WIDTH = 1280
        private const val DECODE_INTERVAL_MS = 150L
    }
}
