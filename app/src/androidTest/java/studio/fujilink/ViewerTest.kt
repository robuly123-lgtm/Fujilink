package studio.fujilink

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.data.SOURCE_BUSY
import studio.fujilink.ui.MonitorScreen
import studio.fujilink.ui.PhotoViewer
import studio.fujilink.ui.ConnectionScreen
import studio.fujilink.usb.Consent
import studio.fujilink.usb.RecordingTarget
import studio.fujilink.usb.ReceivedPhoto
import java.io.File

@RunWith(AndroidJUnit4::class)
class ViewerTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun inlineConnectionGrantsOnlyTheChosenOperationsAcrossBothModesAndDestinations() {
        ui.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        ui.waitUntil(5000) { ui.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
        val labels = ui.activity.resources.getStringArray(R.array.recording_targets)
        val granted = mutableListOf<Consent>()
        var live by mutableStateOf(false)
        var xt5 by mutableStateOf(true)
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    key(live, xt5) { ConnectionScreen(live, xt5, false, {}, {}) { granted.add(it) } }
                }
            }
        }
        fun node(id: Int) = ui.onNodeWithText(ui.activity.getString(id))
        for (monitor in listOf(false, true)) {
            ui.runOnIdle { live = monitor }
            val release = node(R.string.risk_release_stills)
            node(R.string.risk_title).assertIsDisplayed()
            ui.onAllNodes(isDialog()).assertCountEquals(0)
            ui.onAllNodesWithText("AUTO", substring = true).assertCountEquals(0)
            release.performScrollTo().assertIsOn()
            node(R.string.risk_release_note).performScrollTo().assertIsDisplayed()
            for (target in RecordingTarget.entries) {
                if (target != RecordingTarget.UNCHANGED) {
                    ui.onNodeWithText(labels[target.ordinal]).performScrollTo().performClick()
                    node(R.string.risk_write_warning).performScrollTo().assertIsDisplayed()
                    ui.onNodeWithText(ui.activity.getString(R.string.risk_confirm), substring = true).assertIsDisplayed()
                }
                val main = node(when {
                    monitor -> R.string.risk_start_monitor
                    target == RecordingTarget.UNCHANGED -> R.string.risk_collect_only
                    else -> R.string.risk_apply_connect
                })
                main.assertIsDisplayed().assertIsEnabled().performClick()
                ui.runOnIdle {
                    val choice = granted.single()
                    assertTrue(choice.releaseStills)
                    assertFalse(choice.previewCleanup)
                    assertFalse(choice.cameraPriority)
                    assertEquals(target, choice.recording)
                    assertEquals(monitor, choice.monitor)
                    granted.clear()
                }
                if (monitor) {
                    node(R.string.risk_preview_cleanup).assertIsDisplayed().performClick()
                    ui.runOnIdle {
                        val choice = granted.single()
                        assertTrue(choice.previewCleanup && choice.monitor && choice.releaseStills)
                        assertFalse(choice.cameraPriority)
                        assertEquals(target, choice.recording)
                        granted.clear()
                    }
                }
            }
            release.performScrollTo().performClick().assertIsOff()
            node(if (monitor) R.string.risk_preview_cleanup else R.string.risk_apply_connect).performClick()
            ui.runOnIdle {
                assertFalse(granted.single().releaseStills)
                assertEquals(monitor, granted.single().previewCleanup)
                assertEquals(RecordingTarget.PHONE_ONLY, granted.single().recording)
                granted.clear()
            }
        }
        ui.runOnIdle { xt5 = false }
        node(R.string.risk_release_stills).assertDoesNotExist()
        ui.onAllNodesWithText(ui.activity.getString(R.string.mode_live)).onLast().performClick()
        ui.runOnIdle {
            assertFalse(granted.single().releaseStills)
            assertFalse(granted.single().requestsSettings)
        }
    }

    @Test fun cardAndSourceWarningsStayVisibleOnCompactPhotoScreen() {
        ui.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE }
        ui.waitUntil(5000) { ui.activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE }
        val app = ui.activity.application as Fujilink
        val vm = MainViewModel(app)
        val f = File.createTempFile("compact", ".jpg", ui.activity.cacheDir)
        try {
            val b = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
            f.outputStream().use { check(b.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            b.recycle()
            val p = Photo("file", f.toUri().toString(), "FILE.JPG", "FILE.JPG", "", f.length(), 0, 0, 0, SOURCE_BUSY)
            val camera = CameraInfo("test", "X-T5", "", "", emptySet(), emptySet(), emptyList(),
                usbMode = 5, mediaRecord = 4, bufferFree = 10, isFuji = true, releaseStills = true)
            var link by mutableStateOf(LinkState(Phase.READY, camera = camera, sessionMode = Mode.TETHER, photosOnly = true))
            ui.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.3f)) {
                    Box(Modifier.requiredSize(640.dp, 320.dp)) {
                        MonitorScreen(vm, link, Options().forSession(true), {}, {}, {}, {}, {})
                    }
                }
            }
            val warning = ui.onNodeWithText(app.getString(R.string.monitor_media_none))
            warning.assertIsDisplayed()
            val buffer = ui.onNodeWithText(app.getString(R.string.still_active, "10"))
            buffer.assertIsDisplayed()
            app.hub.received.value = ReceivedPhoto(p, SystemClock.elapsedRealtime())
            ui.onNodeWithText("FILE.JPG").assertIsDisplayed()
            ui.onNodeWithText(app.getString(R.string.source_busy)).assertIsDisplayed()
            warning.assertIsDisplayed()
            buffer.assertIsDisplayed()
            ui.runOnIdle { link = link.copy(camera = camera.copy(releasedFiles = 24)) }
            ui.onNodeWithText(app.getString(R.string.still_released_count, 24, "10")).assertIsDisplayed()
            warning.assertIsDisplayed()
            ui.onNodeWithText(app.getString(R.string.meta_film_simulation)).assertIsDisplayed()
        } finally {
            app.hub.received.value = null
            f.delete()
        }
    }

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
            fun text(id: Int) = ui.activity.getString(id)
            fun waitImage() {
                ui.waitUntil(10_000) {
                    ui.onAllNodesWithContentDescription(text(R.string.content_photo_preview)).fetchSemanticsNodes().isNotEmpty()
                }
                ui.waitForIdle()
            }
            waitImage()
            val image = ui.onNodeWithContentDescription(text(R.string.content_photo_preview))
            val bounds = image.fetchSemanticsNode().boundsInRoot
            org.junit.Assert.assertTrue(bounds.width > bounds.height)
            image.performTouchInput { doubleClick() }
            image.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "100%"))
            image.performTouchInput { doubleClick() }
            ui.onNodeWithContentDescription(text(R.string.content_rule_of_thirds)).performClick()
            ui.onNodeWithContentDescription(text(R.string.content_rgb_histogram)).performClick()
            image.performTouchInput { swipeLeft() }
            waitImage()
            ui.onNodeWithText("SECOND.JPG").assertIsDisplayed()
            ui.onNodeWithContentDescription(text(R.string.content_photo_options)).performClick()
            ui.onNodeWithText(text(R.string.sheet_photo_info_title)).assertIsDisplayed()
            ui.onNodeWithText("3072 × 2048").performScrollTo().assertIsDisplayed()
        } finally {
            file.delete()
        }
    }
}
