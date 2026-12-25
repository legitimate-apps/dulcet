package com.legitimateapps.dulcet

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleStartEffect
import com.google.zxing.BinaryBitmap
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

internal fun hasCamera(context: Context) = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)

/**
 * What the camera sees, as a square, while the page is on screen. [onText] hears what each QR in it says, [onBroken] that there is no
 * picture: another app has the camera, or the system keeps it. Nothing is kept. The permission is asked for before.
 */
@Composable
internal fun QrCamera(modifier: Modifier, onBroken: () -> Unit, onText: (String) -> Unit) {
    val context = LocalContext.current
    val seen by rememberUpdatedState(onText)
    val broken by rememberUpdatedState(onBroken)
    val view = remember { TextureView(context) }
    val eye = remember { QrEye(context, view, { broken() }) { seen(it) } }
    LifecycleStartEffect(eye) {
        eye.open()
        onStopOrDispose { eye.close() }
    }
    DisposableEffect(eye) { onDispose { eye.end() } }
    AndroidView({ view }, modifier)
}

/** One camera on one [view]. All of it runs on the main thread, except looking for the QR. */
private class QrEye(
    private val context: Context,
    private val view: TextureView,
    private val broken: () -> Unit,
    private val seen: (String) -> Unit
) {
    private val cameras = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val main = Handler(context.mainLooper)
    private val thread = HandlerThread("join-qr").apply { start() }
    private val looking = Handler(thread.looper)
    private val qr = QRCodeReader()
    private var wanted = false
    private var device: CameraDevice? = null
    private var pictures: ImageReader? = null
    private var size = Size(0, 0)
    private var upright = false

    // Half a turn, or a turn of a large tablet, leaves the view its size and is heard of only here.
    private val displays = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val turned = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) = straighten()

        override fun onDisplayAdded(id: Int) = Unit

        override fun onDisplayRemoved(id: Int) = Unit
    }

    init {
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = start()

            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = straighten()

            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                stop()
                return true
            }

            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
    }

    fun open() {
        wanted = true
        displays.registerDisplayListener(turned, main)
        start()
    }

    fun close() {
        wanted = false
        displays.unregisterDisplayListener(turned)
        stop()
    }

    fun end() {
        close()
        thread.quitSafely()
    }

    private fun stop() {
        device?.close()
        device = null
        // Where the last picture may still be being read.
        pictures?.let { old -> looking.post(old::close) }
        pictures = null
    }

    // The page asks for the permission before this is on it; without it the system throws, and that is a broken camera.
    @SuppressLint("MissingPermission")
    private fun start() {
        if (!wanted || device != null || pictures != null || !view.isAvailable) return
        try {
            val id = cameras.cameraIdList.minByOrNull { if (facing(it) == CameraMetadata.LENS_FACING_BACK) 0 else 1 } ?: return broken()
            val about = cameras.getCameraCharacteristics(id)
            val sizes = about.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return broken()
            val both = sizes.getOutputSizes(SurfaceTexture::class.java).toSet()
            size = sizes.getOutputSizes(ImageFormat.YUV_420_888).filter { it in both }
                .sortedBy { it.width * it.height }
                .let { all -> all.lastOrNull { it.width <= MOST && it.height <= MOST } ?: all.firstOrNull() } ?: return broken()
            upright = (about.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90) % 180 == 0
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            reader.setOnImageAvailableListener({ from -> look(from) }, looking)
            pictures = reader
            straighten()
            cameras.openCamera(id, Opened(reader), main)
        } catch (_: CameraAccessException) {
            fail()
        } catch (_: SecurityException) {
            fail()
        } catch (_: IllegalArgumentException) {
            fail()
        }
    }

    private fun facing(id: String) = cameras.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING)

    private fun fail() {
        stop()
        if (wanted) broken()
    }

    private inner class Opened(private val reader: ImageReader) : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            val texture = view.surfaceTexture
            // The page may have been left and opened again meanwhile.
            if (!wanted || reader !== pictures || texture == null) return camera.close()
            device = camera
            texture.setDefaultBufferSize(size.width, size.height)
            val targets = listOf(Surface(texture), reader.surface)
            try {
                @Suppress("DEPRECATION")
                camera.createCaptureSession(targets, Session(camera, targets), main)
            } catch (_: CameraAccessException) {
                fail()
            } catch (_: IllegalStateException) {
                fail()
            }
        }

        override fun onDisconnected(camera: CameraDevice) {
            camera.close()
            if (camera === device) fail()
        }

        override fun onError(camera: CameraDevice, error: Int) {
            camera.close()
            if (reader === pictures) fail()
        }
    }

    private inner class Session(private val camera: CameraDevice, private val targets: List<Surface>) :
        CameraCaptureSession.StateCallback() {
        override fun onConfigured(session: CameraCaptureSession) {
            if (camera !== device) return
            try {
                val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                targets.forEach(request::addTarget)
                val focus = cameras.getCameraCharacteristics(camera.id).get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                if (focus?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true) {
                    request.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                session.setRepeatingRequest(request.build(), null, main)
            } catch (_: CameraAccessException) {
                fail()
            } catch (_: IllegalStateException) {
                // Closed in the meantime.
            }
        }

        override fun onConfigureFailed(session: CameraCaptureSession) = fail()
    }

    /** The view stretches the picture to its own shape and knows nothing of a turned device. */
    private fun straighten() {
        val width = view.width.toFloat()
        val height = view.height.toFloat()
        if (width == 0f || height == 0f || size.width == 0) return
        val across = (if (upright) size.width else size.height).toFloat()
        val down = (if (upright) size.height else size.width).toFloat()
        val fill = maxOf(width, height) / minOf(across, down)
        val shape = RectF(0f, 0f, across * fill, down * fill).apply { offset((width - width()) / 2, (height - height()) / 2) }
        view.setTransform(
            Matrix().apply {
                setRectToRect(RectF(0f, 0f, width, height), shape, Matrix.ScaleToFit.FILL)
                val turned = when (view.display?.rotation) {
                    Surface.ROTATION_90 -> -90f
                    Surface.ROTATION_180 -> 180f
                    Surface.ROTATION_270 -> 90f
                    else -> 0f
                }
                postRotate(turned, width / 2, height / 2)
            }
        )
    }

    private fun look(from: ImageReader) {
        val text = try {
            from.acquireLatestImage()?.use(::read)
        } catch (_: IllegalStateException) {
            // The page was left in the middle of it.
            null
        } ?: return
        main.post { if (wanted) seen(text) }
    }

    /** The middle square of the grey picture: what the person sees. */
    private fun read(image: Image): String? {
        val grey = image.planes[0]
        val row = grey.rowStride
        val bytes = ByteArray(row * image.height)
        grey.buffer.get(bytes, 0, minOf(bytes.size, grey.buffer.remaining()))
        val side = minOf(image.width, image.height)
        val middle = PlanarYUVLuminanceSource(
            bytes,
            row,
            image.height,
            (image.width - side) / 2,
            (image.height - side) / 2,
            side,
            side,
            false
        )
        return try {
            qr.decode(BinaryBitmap(HybridBinarizer(middle))).text
        } catch (_: ReaderException) {
            null
        } catch (_: RuntimeException) {
            // ZXing trips over some pictures. This is a thread of its own, so it would take the app down.
            null
        } finally {
            qr.reset()
        }
    }

    private companion object {
        /** Enough for a QR across the room, and quick to read. */
        const val MOST = 1_280
    }
}
