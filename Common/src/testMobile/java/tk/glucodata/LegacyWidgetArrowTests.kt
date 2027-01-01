package tk.glucodata

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = LegacyWidgetArrowTests.TestApplication::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LegacyWidgetArrowTests {
    class TestApplication : Applic() {
        override fun onCreate() = Unit
    }

    @Test fun widgetDrawsTheDisplayTurnEvenWhenTheRegressionIsFlat() {
        val app = ApplicationProvider.getApplicationContext<TestApplication>()
        val previous = Applic.app
        Applic.app = app
        try {
            val snapshot = deltaSnapshot()
            fun render(rate: Float, arrowRate: Float): Bitmap {
                val views = RemoteGlucose(72f, 360f, 0.32f, 2, true).widgetRemote(
                    snapshot.copy(rate = rate, arrowRate = arrowRate), "", emptyList()
                )
                val image = views.apply(app, null).findViewById<ImageView>(R.id.arrowandvalue)
                return (image.drawable as BitmapDrawable).bitmap
            }
            val turn = render(-0.24f, -2f)
            assertTrue(turn.sameAs(render(-2f, -2f)))
            assertFalse(turn.sameAs(render(-0.24f, -0.24f)))
        } finally {
            Applic.app = previous
        }
    }
}
