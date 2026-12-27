package tk.glucodata.ui.journal

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], application = Application::class)
class MealPhotoDecodeTests {
    private fun preview(width: Int, height: Int): Bitmap {
        val context = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://photos/meal.jpg")
        val source = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        shadowOf(context.contentResolver).registerInputStream(uri, source.mealJpeg().inputStream())
        return runBlocking { readMealPhoto(context, uri) }
    }

    @Test fun inlineCameraCropsTheRotatedImageToTheVisibleCenter() {
        val upright = Bitmap.createBitmap(480, 640, Bitmap.Config.ARGB_8888)
        upright.setPixel(240, 320, android.graphics.Color.GREEN)
        val frame = upright.mealCrop(2f)
        assertEquals(480, frame.width)
        assertEquals(240, frame.height)
        assertEquals(android.graphics.Color.GREEN, frame.getPixel(240, 120))
        assertEquals(240, frame.mealCrop(1f).width)
        assertEquals(upright, upright.mealCrop(Float.NaN))
    }

    @Test fun citrusHintRequiresAnIsolatedPatchAndAnAdditionalVisualCue() {
        val frame = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
        val paint = android.graphics.Paint().apply { color = android.graphics.Color.rgb(240, 130, 12) }
        val canvas = android.graphics.Canvas(frame)
        canvas.drawCircle(48f, 48f, 24f, paint)
        assertEquals("", citrusClues(frame))
        paint.color = android.graphics.Color.GREEN
        canvas.drawRect(39f, 16f, 50f, 23f, paint)
        org.junit.Assert.assertTrue(citrusClues(frame).contains("mandarin"))
        frame.eraseColor(android.graphics.Color.rgb(240, 130, 12))
        assertEquals("", citrusClues(frame))
    }

    @Test fun smallJpegKeepsItsDimensions() {
        val bitmap = preview(640, 480)
        assertEquals(640, bitmap.width)
        assertEquals(480, bitmap.height)
    }

    @Test fun inMemoryCameraJpegRotatesOnceAndDropsMetadataBeforeSharing() {
        val file = File.createTempFile("capture", ".jpg", RuntimeEnvironment.getApplication().cacheDir)
        try {
            file.writeBytes(Bitmap.createBitmap(1280, 960, Bitmap.Config.ARGB_8888).mealJpeg())
            ExifInterface(file).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
                setAttribute(ExifInterface.TAG_MAKE, "fixture")
                saveAttributes()
            }
            val bitmap = decodeMealPhoto(file.readBytes())
            assertEquals(480, bitmap.width)
            assertEquals(640, bitmap.height)
            val output = ExifInterface(bitmap.mealJpeg().inputStream())
            assertEquals(0, output.rotationDegrees)
            assertNull(output.getAttribute(ExifInterface.TAG_MAKE))
        } finally {
            file.delete()
        }
    }

    @Test fun portraitJpegIsSampledDownToPreviewSize() {
        val bitmap = preview(1536, 2048)
        assertEquals(768, bitmap.width)
        assertEquals(1024, bitmap.height)
    }
}
