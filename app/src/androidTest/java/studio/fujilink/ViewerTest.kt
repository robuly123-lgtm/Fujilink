package studio.fujilink

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.fujilink.data.Photo
import studio.fujilink.ui.PhotoViewer
import java.io.File

@RunWith(AndroidJUnit4::class)
class ViewerTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun previewZoomSwipeAndToolsWorkOnLocalJpeg() {
        ui.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        ui.waitUntil(5_000) { ui.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
        val file = File.createTempFile("viewer", ".jpg", ui.activity.cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(3072, 2048, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xff468993.toInt())
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            bitmap.recycle()
            val photo = Photo("first", file.toUri().toString(), "FIRST.JPG", "FIRST.JPG", "",
                file.length(), 0, 0, 0, "")
            val photos = listOf(photo, photo.copy(sha256 = "second", original = "SECOND.JPG"))
            val vm = MainViewModel(ui.activity.application)
            ui.setContent {
                var id by remember { mutableStateOf("first") }
                MaterialTheme { PhotoViewer(vm, photos, id, { id = it }, {}) }
            }
            fun waitImage() {
                ui.waitUntil(10_000) {
                    ui.onAllNodesWithContentDescription("照片预览").fetchSemanticsNodes().isNotEmpty()
                }
                ui.waitForIdle()
            }
            waitImage()
            val image = ui.onNodeWithContentDescription("照片预览")
            val bounds = image.fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertTrue(bounds.width > bounds.height)
            image.performTouchInput { doubleClick() }
            image.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "100%"))
            image.performTouchInput { doubleClick() }
            ui.onNodeWithContentDescription("九宫格").performClick()
            ui.onNodeWithContentDescription("RGB 直方图").performClick()
            image.performTouchInput { swipeLeft() }
            waitImage()
            ui.onNodeWithText("SECOND.JPG").assertIsDisplayed()
            ui.onNodeWithContentDescription("照片参数").performClick()
            ui.onNodeWithText("照片信息").assertIsDisplayed()
            ui.onNodeWithText("3072 × 2048").performScrollTo().assertIsDisplayed()
        } finally {
            file.delete()
        }
    }
}
