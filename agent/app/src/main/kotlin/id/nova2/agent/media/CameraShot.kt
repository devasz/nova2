package id.nova2.agent.media

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread

/** One-shot Camera2 JPEG capture (PLAN-RAT R5 `camera.shot`). */
object CameraShot {

    @SuppressLint("MissingPermission")
    fun capture(ctx: Context, front: Boolean, onResult: (ByteArray?, String?) -> Unit) {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val thread = HandlerThread("nova2-camera").also { it.start() }
        val handler = Handler(thread.looper)
        try {
            val ids = cm.cameraIdList
            if (ids.isEmpty()) return onResult(null, "no camera")
            val want = if (front) {
                CameraCharacteristics.LENS_FACING_FRONT
            } else {
                CameraCharacteristics.LENS_FACING_BACK
            }
            var camId = ids[0]
            for (id in ids) {
                if (cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == want) {
                    camId = id
                    break
                }
            }
            val ch = cm.getCameraCharacteristics(camId)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val size = map?.getOutputSizes(ImageFormat.JPEG)?.lastOrNull()
                ?: return onResult(null, "no jpeg size")
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1)
            val camHolder = arrayOfNulls<CameraDevice>(1)
            reader.setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage()
                if (img != null) {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    img.close()
                    r.close()
                    camHolder[0]?.close()
                    camHolder[0] = null
                    onResult(bytes, null)
                } else {
                    onResult(null, "no image")
                }
            }, handler)
            cm.openCamera(camId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    camHolder[0] = camera
                    val req = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(reader.surface)
                    }.build()
                    camera.createCaptureSession(
                        listOf(reader.surface),
                        object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(session: CameraCaptureSession) {
                                try {
                                    session.capture(req, object : CameraCaptureSession.CaptureCallback() {}, handler)
                                } catch (t: Throwable) {
                                    onResult(null, t.message ?: "capture failed")
                                }
                            }

                            override fun onConfigureFailed(session: CameraCaptureSession) {
                                onResult(null, "configure failed")
                            }
                        },
                        handler,
                    )
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    onResult(null, "disconnected")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    onResult(null, "camera error $error")
                }
            }, handler)
        } catch (t: Throwable) {
            onResult(null, t.message ?: "camera failed")
        }
    }
}
