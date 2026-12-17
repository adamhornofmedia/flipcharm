package ai.musecharm.flip

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream

/**
 * The Flip's main cameras sit beside the cover screen, so the cover screen is their
 * viewfinder. Shows a live preview in [view] and takes a still for Muse.
 */
class CameraMode(private val ctx: Context, private val owner: LifecycleOwner, val view: PreviewView) {

    private var provider: ProcessCameraProvider? = null
    private var capture: ImageCapture? = null
    var active = false
        private set

    fun start(onError: (String) -> Unit) {
        active = true
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            try {
                val p = future.get()
                provider = p
                val size = ResolutionSelector.Builder()
                    .setResolutionStrategy(ResolutionStrategy(android.util.Size(1280, 960),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                    .build()
                val preview = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
                capture = ImageCapture.Builder()
                    .setResolutionSelector(size)
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation(view.display?.rotation ?: 0)
                    .build()
                p.unbindAll()
                p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
            } catch (e: Exception) {
                active = false
                onError(e.message ?: tr(R.string.camera_cant_start))
            }
        }, ContextCompat.getMainExecutor(ctx))
    }

    fun stop() {
        active = false
        provider?.unbindAll()
        capture = null
    }

    /** Take a photo; [done] gets an upright JPEG (max 1280 px, well under Muse's 2 MiB) or null. */
    fun takePhoto(done: (ByteArray?) -> Unit) {
        val c = capture ?: return done(null)
        c.takePicture(ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val jpeg = runCatching { upright(image) }.getOrNull()
                image.close()
                done(jpeg)
            }
            override fun onError(exc: ImageCaptureException) = done(null)
        })
    }

    private fun upright(image: ImageProxy): ByteArray {
        val buf = image.planes[0].buffer
        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        val rotation = image.imageInfo.rotationDegrees
        val scale = minOf(1f, 1280f / maxOf(bmp.width, bmp.height))
        if (rotation != 0 || scale < 1f) {
            val m = Matrix().apply { postScale(scale, scale); postRotate(rotation.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }
}
