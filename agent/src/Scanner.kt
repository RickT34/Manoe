package io.droidbox.agent

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.SystemClock
import android.util.Size
import android.view.*
import android.widget.*
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max

/** A single foreground scan. Camera callbacks and ownership changes run on the UI thread. */
internal class Scanner(
    private val activity: Activity,
    private val finish: (String?, String?) -> Unit
) : TextureView.SurfaceTextureListener, DisplayManager.DisplayListener {
    private val camera = activity.getSystemService(CameraManager::class.java)
    private val displays = activity.getSystemService(DisplayManager::class.java)
    private val dialog = Dialog(activity, android.R.style.Theme_Material_NoActionBar)
    private val preview = TextureView(activity)
    private val decoder = Executors.newSingleThreadExecutor()
    private var session: CameraCaptureSession? = null
    private var device: CameraDevice? = null
    private var reader: ImageReader? = null
    private var output: Surface? = null
    private var sensor = 0
    private var front = false
    private var closed = false
    private var decoding = false
    private var nextFrame = 0L

    fun show() {
        val layout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(15, 22, 26))
            setOnApplyWindowInsetsListener { view, insets ->
                val pad = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(pad.left, pad.top, pad.right, pad.bottom)
                insets
            }
        }
        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()
        layout.addView(TextView(activity).apply {
            text = "扫描 DroidBox 配对码"
            gravity = Gravity.CENTER
            textSize = 19f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(20), dp(12), dp(20))
        })
        layout.addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
        val controls = LinearLayout(activity).apply {
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        fun button(label: String, action: () -> Unit) {
            controls.addView(Button(dialog.context).apply {
                text = label
                filterTouchesWhenObscured = true
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
        button("取消") { end() }
        button("粘贴链接") { end(message = "") }
        layout.addView(controls)
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            setDecorFitsSystemWindows(false)
        }
        dialog.setContentView(layout)
        dialog.setOnCancelListener { end() }
        preview.surfaceTextureListener = this
        displays.registerDisplayListener(this, null)
        dialog.show()
    }

    fun close() {
        if (closed) return
        closed = true
        displays.unregisterDisplayListener(this)
        preview.surfaceTextureListener = null
        session?.close()
        device?.close()
        reader?.close()
        output?.release()
        decoder.shutdownNow()
        dialog.dismiss()
    }

    private fun end(text: String? = null, message: String? = null) {
        if (closed) return
        close()
        finish(text, message)
    }

    private fun unavailable() = end(message = "相机不可用，请检查权限或粘贴链接。")

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        if (closed) return
        try {
            val cameras = camera.cameraIdList.map { it to camera.getCameraCharacteristics(it) }
            val (id, info) = cameras.firstOrNull {
                it.second[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameras.firstOrNull() ?: return unavailable()
            val map = info[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP] ?: return unavailable()
            val streams = map.getOutputSizes(ImageFormat.YUV_420_888).toSet()
            val size = map.getOutputSizes(SurfaceTexture::class.java)
                .filter { it in streams && it.width * it.height <= 1920 * 1080 }
                .minByOrNull { abs(max(it.width, it.height) - 1280) } ?: return unavailable()
            sensor = info[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
            front = info[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
            texture.setDefaultBufferSize(size.width, size.height)
            output = Surface(texture)
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also {
                it.setOnImageAvailableListener({ source -> frame(source, size) }, null)
            }
            transform()
            camera.openCamera(id, activity.mainExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(cam: CameraDevice) {
                    if (closed) return cam.close()
                    device = cam
                    try {
                        configure(cam, info)
                    } catch (_: Exception) { unavailable() }
                }
                override fun onDisconnected(cam: CameraDevice) { cam.close(); unavailable() }
                override fun onError(cam: CameraDevice, error: Int) { cam.close(); unavailable() }
            })
        } catch (_: Exception) { unavailable() }
    }

    private fun configure(cam: CameraDevice, info: CameraCharacteristics) {
        val targets = listOf(output!!, reader!!.surface)
        val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            targets.forEach(::addTarget)
            val focus = CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            if (info[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.contains(focus) == true)
                set(CaptureRequest.CONTROL_AF_MODE, focus)
        }.build()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(active: CameraCaptureSession) {
                if (closed) return active.close()
                session = active
                try {
                    active.setRepeatingRequest(request, null, null)
                } catch (_: Exception) { unavailable() }
            }
            override fun onConfigureFailed(active: CameraCaptureSession) { active.close(); unavailable() }
        }
        cam.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
            targets.map { OutputConfiguration(it) }, activity.mainExecutor, callback))
    }

    private fun frame(source: ImageReader, size: Size) {
        if (closed) return
        try {
            val pixels = source.acquireLatestImage()?.use { image ->
                if (decoding || SystemClock.elapsedRealtime() < nextFrame) return
                val y = image.planes.first()
                check(y.pixelStride == 1)
                luminance(y.buffer, size.width, size.height, y.rowStride)
            } ?: return
            decoding = true
            nextFrame = SystemClock.elapsedRealtime() + 180
            decoder.execute {
                val text = try { readQr(pixels, size.width, size.height) }
                    catch (_: RuntimeException) { null }
                    finally { pixels.fill(0) }
                activity.runOnUiThread {
                    decoding = false
                    if (!closed && text != null) end(text)
                }
            }
        } catch (_: Exception) { unavailable() }
    }

    private fun transform() {
        val src = reader ?: return
        val w = preview.width.toFloat()
        val h = preview.height.toFloat()
        if (w == 0f || h == 0f) return
        val turn = (activity.display?.rotation ?: 0) * 90
        val angle = (sensor + (if (front) turn else -turn) + 360) % 360
        val flip = angle % 180 != 0
        val scale = max((if (flip) h else w) / src.width, (if (flip) w else h) / src.height)
        preview.setTransform(Matrix().apply {
            setScale(scale * src.width / w, scale * src.height / h, w / 2, h / 2)
            postRotate(angle.toFloat(), w / 2, h / 2)
        })
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = transform()
    override fun onDisplayChanged(id: Int) = transform()
    override fun onDisplayAdded(id: Int) {}
    override fun onDisplayRemoved(id: Int) {}
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        if (!closed) unavailable()
        return true
    }
}
