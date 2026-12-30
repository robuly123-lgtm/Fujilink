package studio.fujilink

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.annotation.StringRes
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.exifinterface.media.ExifInterface
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Before
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.data.SOURCE_BUSY
import studio.fujilink.data.SOURCE_VERIFIED
import studio.fujilink.ui.decodeViewfinder
import studio.fujilink.usb.LiveFeed
import studio.fujilink.usb.ReceivedPhoto
import studio.fujilink.usb.RecordingTarget
import studio.fujilink.usb.SessionQueue
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(AndroidJUnit4::class)
class StartupModeTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val app get() = ui.activity.application as Fujilink
    private fun label(id: Int) = ui.activity.getString(id)

    @Test fun launchSelectsBeforeUsbAndPreservesOtherImportPreferences() {
        val original = app.prefs.state.value
        val hub = app.hub
        try {
            app.prefs.edit { it.copy(mode = Mode.READER, readerRule = Selection.MANUAL, auto = false,
                tetherRule = Selection.MANUAL, filter = Filter.RAF, autoPreview = false) }
            hub.discover(explicit = true)
            assertEquals(Phase.IDLE, hub.state.value.phase)
            ui.onNodeWithText(label(R.string.mode_live)).assertIsDisplayed()
            ui.onNodeWithText(label(R.string.mode_reader)).assertIsDisplayed()
            ui.onNodeWithText(label(R.string.mode_instant)).assertIsDisplayed().performClick()
            ui.onNodeWithText(label(R.string.status_disconnected)).assertIsDisplayed()
            assertEquals(Mode.TETHER, app.prefs.state.value.mode)
            assertFalse(app.prefs.state.value.useViewfinder)
            ui.activityRule.scenario.recreate()
            ui.onNodeWithText(label(R.string.status_disconnected)).assertIsDisplayed()
            ui.onNodeWithContentDescription(label(R.string.action_more_tools)).performClick()
            ui.onNodeWithText(label(R.string.tab_settings)).performScrollTo().performClick()
            ui.onNodeWithText(label(R.string.instant_transfer_rules)).assertExists()
            hub.state.value = LinkState(Phase.CONFIRM, xt5Confirmation = 1)
            val connect = ui.onNodeWithText(label(R.string.risk_collect_only))
            connect.assertIsDisplayed().assertIsEnabled()
            ui.onAllNodes(isDialog()).assertCountEquals(0)
            ui.onNodeWithText(label(R.string.risk_release_stills)).performScrollTo().assertIsOn()
            ui.onNodeWithText(label(R.string.risk_preview_cleanup)).assertDoesNotExist()
            val choices = ui.activity.resources.getStringArray(R.array.recording_targets)
            ui.onNodeWithText(choices[RecordingTarget.UNCHANGED.ordinal]).performScrollTo().assertIsSelected()
            ui.onNodeWithText(choices[RecordingTarget.PHONE_ONLY.ordinal]).performClick().assertIsSelected()
            connect.assertDoesNotExist()
            ui.onNodeWithText(label(R.string.risk_preview_cleanup)).assertDoesNotExist()
            ui.onNodeWithText(label(R.string.risk_release_note)).performScrollTo().assertIsDisplayed()
            ui.onNodeWithText(label(R.string.risk_confirm), substring = true).assertIsDisplayed()
            ui.onNodeWithText(label(R.string.risk_apply_connect)).assertIsEnabled()
            val session = SessionQueue("usb", Mode.TETHER, false)
            hub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, monitorSession = session.monitorSession,
                photosOnly = session.photosOnly)
            ui.onNodeWithText(label(R.string.status_no_live_auto_preview)).assertIsDisplayed()
            assertTrue(hub.monitoring.value)
            hub.offerModes()
            assertFalse(hub.choosingMode.value)
            assertFalse(app.prefs.state.value.auto)
            assertFalse(app.prefs.state.value.autoPreview)
            assertEquals(Filter.RAF, app.prefs.state.value.filter)
            hub.state.value = LinkState()
            ui.onNodeWithContentDescription(label(R.string.choose_capture_mode)).performClick()
            ui.onNodeWithText(label(R.string.mode_reader)).performClick()
            ui.waitForIdle()
            assertEquals(Mode.READER, app.prefs.state.value.mode)
            assertEquals(Selection.MANUAL, app.prefs.state.value.rule)
        } finally {
            hub.state.value = LinkState()
            app.prefs.edit { original }
        }
    }
}

@RunWith(AndroidJUnit4::class)
class NavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val hub get() = (compose.activity.application as Fujilink).hub
    private fun s(@StringRes id: Int, vararg args: Any): String = compose.activity.getString(id, *args)

    @Before fun selectMonitor() {
        compose.onNodeWithText(s(R.string.mode_live)).performClick()
        compose.waitForIdle()
    }

    @Test fun launcherRequestsBothLandscapeDirectionsAndFitsConnectionControls() {
        hub.state.value = LinkState()
        compose.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, compose.activity.requestedOrientation)
        assertEquals(Configuration.ORIENTATION_LANDSCAPE, compose.activity.resources.configuration.orientation)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(root.width > root.height)
        for (label in listOf(s(R.string.status_disconnected), s(R.string.status_idle_detail))) {
            val bounds = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.left >= 0 && bounds.top >= 0 && bounds.right <= root.width && bounds.bottom <= root.height)
        }
    }

    @Test fun monitorOpensOfflineAndSecondaryPagesRemainAccessible() {
        hub.state.value = LinkState()
        fun tap(text: String) {
            compose.onNodeWithText(text).performClick()
            compose.waitForIdle()
        }
        fun page(text: String) {
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).performClick()
            compose.onNodeWithText(text).performScrollTo().performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText(s(R.string.status_disconnected)).assertIsDisplayed()
        compose.onNodeWithText(s(R.string.tab_settings)).assertDoesNotExist()
        compose.onNodeWithText(s(R.string.tab_queue)).assertDoesNotExist()
        compose.onNodeWithText(s(R.string.mode_tether)).assertDoesNotExist()
        compose.onNodeWithText(s(R.string.xt5_connection_guide)).assertDoesNotExist()
        tap(s(R.string.status_disconnected))
        compose.onNodeWithText("OTG", substring = true).assertIsDisplayed()
        page(s(R.string.xt5_connection_guide))
        compose.onNodeWithText(s(R.string.guide_step1_title)).assertIsDisplayed()
        compose.onNodeWithText(s(R.string.guide_step2_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(s(R.string.action_back)).performClick()
        page(s(R.string.tab_connection))
        compose.onNodeWithText(s(R.string.mode_tether)).assertIsDisplayed()
        tap(s(R.string.back_to_monitor))
        compose.onNodeWithText(s(R.string.status_disconnected)).assertIsDisplayed()
        page(s(R.string.tab_camera))
        compose.onNodeWithText(s(R.string.gallery_disconnected_title)).assertIsDisplayed()
        page(s(R.string.tab_queue))
        compose.onNodeWithText(s(R.string.queue_empty_title)).assertIsDisplayed()
        page(s(R.string.tab_local))
        compose.onNodeWithText(s(R.string.album_empty_title)).assertIsDisplayed()
        compose.onNodeWithContentDescription(s(R.string.action_favorites_only)).performClick()
        compose.onNodeWithText(s(R.string.album_favorites_empty_title)).assertIsDisplayed()
        tap(s(R.string.action_view_all))
        compose.onNodeWithText(s(R.string.album_empty_title)).assertIsDisplayed()
        page(s(R.string.tab_settings))
        compose.onNodeWithText(s(R.string.settings_notification)).assertExists()
        compose.onNodeWithText(s(R.string.settings_readback_source)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(s(R.string.settings_usb_diagnostics)).performScrollTo().performClick()
        compose.onNodeWithText(s(R.string.diagnostics_export_action)).performScrollTo().assertIsDisplayed()
    }

    @Test fun compactSettingsKeepFullRowsTappableAndConsentVisible() {
        val app = compose.activity.application as Fujilink
        val original = app.prefs.state.value
        try {
            app.hub.state.value = LinkState()
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).performClick()
            compose.onNodeWithText(s(R.string.tab_settings)).performScrollTo().performClick()
            val row = compose.onNodeWithText(s(R.string.settings_readback_source)).performScrollTo().assertIsDisplayed()
            row.performClick()
            compose.waitForIdle()
            assertEquals(!original.readBackSource, app.prefs.state.value.readBackSource)
            row.performClick()
            compose.waitForIdle()
            assertEquals(original.readBackSource, app.prefs.state.value.readBackSource)
            compose.onNodeWithText(s(R.string.back_to_monitor)).performClick()
            app.hub.state.value = LinkState(Phase.CONFIRM, xt5Confirmation = 1)
            compose.onNodeWithText(s(R.string.risk_title)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.risk_release_stills)).performScrollTo().assertIsOn()
            compose.onNodeWithText(s(R.string.risk_options_expand)).performScrollTo().performClick()
            target(RecordingTarget.PHONE_AND_CARD).performScrollTo().performClick()
            compose.onNodeWithText(s(R.string.risk_confirm), substring = true).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.risk_preview_cleanup)).assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText(s(R.string.action_cancel)).assertIsDisplayed().performClick()
        } finally {
            app.prefs.edit { original }
            app.hub.state.value = LinkState()
        }
    }

    @Test fun monitorExplainsPermissionsModesAndRecoveryWithoutTransientNotices() {
        val states = hub.state
        try {
            states.value = LinkState(Phase.PERMISSION)
            compose.onNodeWithText(s(R.string.status_permission_title)).assertIsDisplayed()
            val reason = s(R.string.usb_permission_denied_retry)
            states.value = LinkState(Phase.ERROR, message = reason)
            compose.onNodeWithText(s(R.string.status_error_title)).assertIsDisplayed()
            compose.mainClock.advanceTimeBy(6000)
            compose.onNodeWithText(reason).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.connection_reconnect)).assertIsDisplayed()
            val reconnect = s(R.string.status_reconnecting, 1)
            val busy = s(R.string.usb_interface_busy)
            states.value = LinkState(Phase.RECONNECTING, message = reconnect, reason = busy)
            compose.onNodeWithText(reconnect).assertIsDisplayed()
            compose.onNodeWithText(busy).assertIsDisplayed()
            states.value = LinkState(Phase.READY, sessionMode = Mode.READER)
            compose.onNodeWithText(s(R.string.status_reader_no_live_detail).substringBefore("\n"), substring = true)
                .assertIsDisplayed()
            states.value = states.value.copy(transferIssue = NoSpace().detail)
            compose.onNodeWithText(NoSpace().detail, substring = true).assertIsDisplayed()
            states.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, reason = s(R.string.live_no_store))
            compose.onNodeWithText(s(R.string.live_no_store), substring = true).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.action_retry_live)).assertDoesNotExist()
        } finally { states.value = LinkState() }
    }

    @Test fun successfulMonitorSessionOpensOnceAndRespectsOtherPagesOnReconnect() {
        val appHub = hub
        fun openSettings() {
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).performClick()
            compose.onNodeWithText(s(R.string.tab_settings)).performScrollTo().performClick()
            compose.onNodeWithText(s(R.string.settings_notification)).assertExists()
        }
        try {
            appHub.state.value = LinkState()
            openSettings()
            val states = appHub.state
            for (mode in Mode.entries) {
                states.value = LinkState(Phase.READY, sessionMode = mode)
                compose.waitForIdle()
                assertFalse(appHub.monitoring.value)
            }
            val ready = LinkState(Phase.READY, sessionMode = Mode.TETHER, liveSupported = true, monitorSession = 11)
            states.value = ready.copy(phase = Phase.OPENING)
            compose.waitForIdle()
            assertFalse(appHub.monitoring.value)
            states.value = ready.copy(phase = Phase.SCANNING)
            compose.onNodeWithText(s(R.string.status_scanning_title)).assertIsDisplayed()
            states.value = ready
            compose.onNodeWithText(s(R.string.status_obtaining_live)).assertIsDisplayed()
            assertTrue(appHub.monitoring.value)
            openSettings()
            states.value = ready.copy(phase = Phase.RECONNECTING)
            compose.waitForIdle()
            states.value = ready
            compose.waitForIdle()
            assertFalse(appHub.monitoring.value)
            states.value = ready.copy(monitorSession = 12)
            compose.onNodeWithText(s(R.string.status_obtaining_live)).assertIsDisplayed()
            assertTrue(appHub.monitoring.value)
        } finally { appHub.state.value = LinkState() }
    }

    @Test fun interruptedMonitorLabelsSavedReviewDuringTransferAndReturnsOnlyOnFreshLiveFrame() {
        val file = File.createTempFile("monitor", ".jpg", compose.activity.cacheDir)
        try {
            val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            image.eraseColor(Color.BLUE)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            image.recycle()
            val shot = Photo("saved", file.toUri().toString(), "SAVED.JPG", "SAVED.JPG", "",
                file.length(), 0, 0, 0, SOURCE_VERIFIED)
            val label = s(R.string.live_review_description, shot.original)
            hub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, liveSupported = true)
            hub.live.value = LiveFeed(issue = s(R.string.live_stale_readonly))
            hub.received.value = ReceivedPhoto(shot, SystemClock.elapsedRealtime() - 4000)
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.live_view)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.live_stale_readonly)).assertIsDisplayed()
            val attempt = hub.previewAttempt.value
            compose.onNodeWithText(s(R.string.action_retry_live)).assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(attempt + 1, hub.previewAttempt.value) }
            hub.progress.value = Progress("next", "NEXT.RAF", TransferStage.COPYING)
            compose.onNodeWithText("NEXT.RAF", substring = true).assertIsDisplayed()
            compose.onNodeWithContentDescription(label).assertIsDisplayed()
            hub.live.value = LiveFeed(file.readBytes(), SystemClock.elapsedRealtime() - 3000)
            hub.progress.value = null
            compose.onNodeWithText(label).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.live_view)).assertDoesNotExist()
            hub.live.value = LiveFeed(file.readBytes(), SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription(s(R.string.live_view_description)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(label).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.live_view)).assertIsDisplayed()
        } finally {
            hub.progress.value = null
            hub.received.value = null
            hub.live.value = LiveFeed()
            hub.state.value = LinkState()
            file.delete()
        }
    }

    @Test fun savedThumbnailNeverReplacesLiveOrOverlapsNextTransfer() {
        val appHub = hub
        val file = File.createTempFile("review", ".jpg", compose.activity.cacheDir)
        try {
            val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
            image.recycle()
            val saved = Photo("review", file.toUri().toString(), "REVIEW.JPG", "REVIEW.JPG", "",
                file.length(), 0, 0, 0, SOURCE_VERIFIED)
            assertTrue((compose.activity.application as Fujilink).prefs.state.value.autoPreview)
            appHub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, liveSupported = true)
            compose.onNodeWithText(s(R.string.status_obtaining_live)).assertIsDisplayed()
            appHub.received.value = ReceivedPhoto(saved, SystemClock.elapsedRealtime())
            compose.onNodeWithText(s(R.string.verified_original)).assertIsDisplayed()
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription(s(R.string.live_review_description, "REVIEW.JPG"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("REVIEW.JPG").assertIsDisplayed()
            compose.onNodeWithText(s(R.string.live_view)).assertDoesNotExist()
            appHub.live.value = LiveFeed(file.readBytes(), SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithText(s(R.string.live_view)).fetchSemanticsNodes().isNotEmpty()
            }
            val live = compose.onNodeWithContentDescription(s(R.string.live_view_description))
            val area = live.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            appHub.received.value = ReceivedPhoto(saved.copy(sha256 = "second", original = "SECOND.JPG",
                sourceCheck = SOURCE_BUSY),
                SystemClock.elapsedRealtime())
            compose.onNodeWithText("SECOND.JPG").assertIsDisplayed()
            compose.onNodeWithText(s(R.string.verified_disk_only)).assertIsDisplayed()
            assertEquals(area, live.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
            val thumb = compose.onNodeWithContentDescription(s(R.string.live_review_description, "SECOND.JPG"))
            assertTrue(thumb.assertHasClickAction().fetchSemanticsNode().boundsInRoot.width < area.width / 2)
            compose.onNodeWithText(s(R.string.verified_original)).assertDoesNotExist()
            compose.onNodeWithText("REVIEW.JPG").assertDoesNotExist()
            appHub.progress.value = Progress("third", "THIRD.RAF", TransferStage.COPYING)
            compose.onNodeWithText("THIRD.RAF").assertIsDisplayed()
            thumb.assertDoesNotExist()
            live.assertDoesNotExist()
            appHub.live.value = LiveFeed()
            appHub.progress.value = null
            compose.onNodeWithText(s(R.string.source_busy)).assertIsDisplayed()
            compose.mainClock.advanceTimeBy(3000)
            appHub.live.value = LiveFeed(file.readBytes(), SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithText(s(R.string.live_view)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("SECOND.JPG").assertDoesNotExist()
            appHub.state.value = LinkState()
            compose.onNodeWithText(s(R.string.status_disconnected)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.verified_original)).assertDoesNotExist()
            compose.onNodeWithContentDescription(s(R.string.live_view_description)).assertDoesNotExist()
        } finally {
            appHub.progress.value = null
            appHub.received.value = null
            appHub.live.value = LiveFeed()
            appHub.state.value = LinkState()
            file.delete()
        }
    }

    private fun target(choice: RecordingTarget) = compose.onNodeWithText(
        compose.activity.resources.getStringArray(R.array.recording_targets)[choice.ordinal])

    @Test fun connectionPageNamesSelectedChangesAndResetsChoicesForEachAttachment() {
        val app = compose.activity.application as Fujilink
        val original = app.prefs.state.value
        try {
            hub.state.value = LinkState(Phase.CONFIRM, "usb", xt5Confirmation = 1)
            val unchanged = target(RecordingTarget.UNCHANGED)
            val card = target(RecordingTarget.PHONE_AND_CARD)
            val phone = target(RecordingTarget.PHONE_ONLY)
            val consent = compose.onNodeWithText(s(R.string.risk_confirm), substring = true)
            val release = compose.onNodeWithText(s(R.string.risk_release_stills))
            val apply = compose.onNodeWithText(s(R.string.risk_preview_cleanup))
            compose.onAllNodes(isDialog()).assertCountEquals(0)
            compose.onAllNodesWithText("AUTO", substring = true).assertCountEquals(0)
            val notes = compose.activity.resources.getStringArray(R.array.recording_notes)
            assertEquals(RecordingTarget.entries.size, notes.size)
            unchanged.performScrollTo().assertIsSelected()
            apply.assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText(s(R.string.risk_apply_connect)).assertDoesNotExist()
            card.assertIsNotSelected().performClick().assertIsSelected()
            compose.onNodeWithText(s(R.string.risk_request_raw_jpeg)).performScrollTo().assertIsDisplayed()
            consent.assertIsDisplayed().assertHasNoClickAction()
            apply.assertIsEnabled()
            phone.performScrollTo().performClick().assertIsSelected()
            card.assertIsNotSelected()
            unchanged.assertIsNotSelected()
            compose.onNodeWithText(notes[RecordingTarget.PHONE_ONLY.ordinal]).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(s(R.string.risk_request_raw_jpeg)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.risk_start_monitor)).assertIsDisplayed()
            consent.assertIsDisplayed()
            release.performScrollTo().assertIsOn().performClick().assertIsOff()
            apply.assertIsEnabled()
            unchanged.performScrollTo().performClick().assertIsSelected()
            consent.assertDoesNotExist()
            apply.assertIsEnabled()
            phone.performScrollTo().performClick()
            consent.assertIsDisplayed()
            hub.state.value = LinkState(Phase.CONFIRM, "usb", xt5Confirmation = 2)
            unchanged.performScrollTo().assertIsSelected()
            consent.assertDoesNotExist()
            release.performScrollTo().assertIsOn()
            apply.assertIsEnabled()
            assertEquals(original, app.prefs.state.value)
        } finally { hub.state.value = LinkState() }
    }

    @Test fun explicitPhoneDestinationRequiresResumingAPausedQueue() {
        val previous = hub.paused.value
        try {
            hub.paused.value = true
            hub.state.value = LinkState(Phase.CONFIRM, xt5Confirmation = 1)
            target(RecordingTarget.PHONE_ONLY).performScrollTo().performClick()
            compose.onNodeWithText(s(R.string.risk_confirm), substring = true).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.risk_preview_cleanup)).assertDoesNotExist()
            assertTrue(hub.paused.value)
            compose.onNodeWithText(s(R.string.queue_paused) + " · " + s(R.string.action_resume))
                .performClick()
            compose.onNodeWithText(s(R.string.risk_preview_cleanup)).assertIsEnabled()
            assertFalse(hub.paused.value)
        } finally {
            hub.state.value = LinkState()
            hub.paused.value = previous
        }
    }

    @Test fun cameraSettingsAreExplicitAndTheConnectionPageNeverRequiresAnAutoCheckbox() {
        val states = hub.state
        try {
            states.value = LinkState(Phase.CONFIRM, xt5Confirmation = 1)
            compose.onNodeWithText(s(R.string.risk_title), substring = true).assertIsDisplayed()
            val cleanup = compose.onNodeWithText(s(R.string.risk_preview_cleanup))
            val release = compose.onNodeWithText(s(R.string.risk_release_stills))
            release.performScrollTo().assertIsOn()
            cleanup.assertIsDisplayed().assertHasClickAction()
            compose.onNodeWithText(s(R.string.risk_confirm), substring = true).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.risk_options_expand)).performScrollTo().performClick()
            compose.onNodeWithText(s(R.string.risk_request_live)).performScrollTo().performClick()
            cleanup.assertDoesNotExist()
            release.assertIsEnabled()
            compose.onNodeWithText(s(R.string.risk_request_camera_priority)).performScrollTo().performClick()
            compose.onNodeWithText(s(R.string.risk_confirm), substring = true).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.risk_apply_connect)).assertIsEnabled()
            target(RecordingTarget.PHONE_AND_CARD).performScrollTo().performClick()
            compose.onNodeWithText(s(R.string.risk_confirm), substring = true).assertIsDisplayed()
            compose.onAllNodesWithText("AUTO", substring = true).assertCountEquals(0)
            compose.onNodeWithText(s(R.string.action_cancel)).performClick()
            compose.onNodeWithText(s(R.string.status_disconnected)).assertIsDisplayed()
            states.value = LinkState(Phase.CONFIRM, xt5Confirmation = 2)
            cleanup.assertIsDisplayed()
            release.performScrollTo().assertIsOn()
        } finally { states.value = LinkState() }
    }

    @Test fun viewfinderSettingTurnsConsentIntoPhotosOnlyWithoutCleanup() {
        val app = compose.activity.application as Fujilink
        val original = app.prefs.state.value
        try {
            app.prefs.edit { it.copy(useViewfinder = true) }
            hub.state.value = LinkState()
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).performClick()
            compose.onNodeWithText(s(R.string.tab_settings)).performScrollTo().performClick()
            val toggle = compose.onNodeWithText(s(R.string.settings_use_viewfinder)).performScrollTo().assertIsDisplayed()
            toggle.assertIsOn().performClick()
            compose.waitForIdle()
            assertFalse(app.prefs.state.value.useViewfinder)
            toggle.assertIsOff()
            compose.onNodeWithText(s(R.string.settings_viewfinder_disabled_detail)).performScrollTo().assertIsDisplayed()
            hub.state.value = LinkState(Phase.CONFIRM)
            compose.onNodeWithText(s(R.string.risk_viewfinder_off)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.risk_collect_only)).assertIsEnabled()
            compose.onNodeWithText(s(R.string.risk_release_stills)).assertDoesNotExist()
            target(RecordingTarget.PHONE_ONLY).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.risk_request_live)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.risk_preview_cleanup)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.action_cancel)).performClick()
            compose.waitForIdle()
            toggle.performScrollTo().assertIsOff().performClick()
            compose.waitForIdle()
            assertTrue(app.prefs.state.value.useViewfinder)
            toggle.assertIsOn()
        } finally {
            app.prefs.edit { original }
            hub.state.value = LinkState()
        }
    }

    @Test fun viewfinderOffShowsLatestPhotoExposureAndOpensZoomableViewer() {
        val app = compose.activity.application as Fujilink
        val original = app.prefs.state.value
        val file = File.createTempFile("exposure", ".jpg", compose.activity.cacheDir)
        try {
            app.prefs.edit { it.copy(useViewfinder = false, autoPreview = false, auto = false) }
            val image = Bitmap.createBitmap(3000, 2000, Bitmap.Config.ARGB_8888)
            image.eraseColor(0xff335577.toInt())
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            image.recycle()
            ExifInterface(file.absolutePath).apply {
                setAttribute(ExifInterface.TAG_EXPOSURE_TIME, "0.004")
                setAttribute(ExifInterface.TAG_F_NUMBER, "2.8")
                setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, "400")
                val maker = ByteBuffer.allocate(30).order(ByteOrder.LITTLE_ENDIAN)
                    .put("FUJIFILM".toByteArray()).putInt(12).putShort(1).putShort(0x1401)
                    .putShort(3).putInt(1).putShort(0x600).putShort(0).putInt(0).array()
                setAttribute(ExifInterface.TAG_MAKER_NOTE, String(maker, Charsets.US_ASCII))
                saveAttributes()
            }
            val photo = Photo("exposure", file.toUri().toString(), "EXPOSURE.JPG", "EXPOSURE.JPG", "",
                file.length(), 0, 0, 0, SOURCE_VERIFIED)
            val camera = CameraInfo("usb", "X-T5", "", "", emptySet(), emptySet(), emptyList(),
                usbMode = 5, mediaRecord = 4, bufferFree = 8, isFuji = true)
            hub.state.value = LinkState(Phase.READY, camera = camera, sessionMode = Mode.TETHER, liveSupported = false,
                monitorSession = 43, photosOnly = true)
            hub.live.value = LiveFeed()
            hub.received.value = ReceivedPhoto(photo, SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("1/250 s").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("EXPOSURE.JPG").assertIsDisplayed()
            compose.onNodeWithText("ƒ/2.8").assertIsDisplayed()
            compose.onNodeWithText("ISO").assertIsDisplayed()
            compose.onNodeWithText("400").assertIsDisplayed()
            compose.onNodeWithText("CLASSIC CHROME").assertIsDisplayed()
            compose.onNodeWithText(s(R.string.monitor_media_none)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.still_inactive, 8)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.status_obtaining_live)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.live_view)).assertDoesNotExist()
            val shot = compose.onNodeWithContentDescription(s(R.string.live_review_description, "EXPOSURE.JPG"))
            val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
            val bounds = shot.fetchSemanticsNode().boundsInRoot
            assertEquals("Photo canvas must fill the screen behind the controls", root, bounds)
            fun assertPixels(filled: Boolean) {
                val bitmap = shot.captureToImage().asAndroidBitmap()
                val middle = bitmap.height / 2
                assertTrue(Color.blue(bitmap.getPixel(bitmap.width / 2, middle)) > 90)
                val edge = Color.blue(bitmap.getPixel(bitmap.width / 10, middle))
                assertTrue("Unexpected side margin: filled=$filled, blue=$edge", if (filled) edge > 90 else edge < 10)
            }
            assertPixels(true)
            compose.onNodeWithText(s(R.string.photo_fit)).performClick()
            assertPixels(false)
            val fitted = shot.fetchSemanticsNode().boundsInRoot
            assertTrue(fitted.top >= compose.onNodeWithText("EXPOSURE.JPG").fetchSemanticsNode().boundsInRoot.bottom)
            assertTrue(fitted.bottom <= compose.onNodeWithText(s(R.string.monitor_media_none)).fetchSemanticsNode().boundsInRoot.top)
            compose.onNodeWithText(s(R.string.photo_fill)).performClick()
            assertPixels(true)
            shot.performTouchInput { doubleClick() }
            shot.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "100%"))
            shot.performTouchInput {
                down(0, center - Offset(70f, 0f))
                down(1, center + Offset(70f, 0f))
                moveTo(0, center - Offset(130f, 0f))
                moveTo(1, center + Offset(130f, 0f))
                up(0)
                up(1)
            }
            assertTrue(shot.fetchSemanticsNode().config[SemanticsProperties.StateDescription].removeSuffix("%").toInt() > 100)
            compose.onNodeWithText(s(R.string.photo_fit)).performClick()
            compose.onNodeWithText(s(R.string.photo_fill)).assertIsDisplayed()
            shot.performClick()
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription(s(R.string.content_photo_preview)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("1/250 s").assertIsDisplayed()
            compose.onNodeWithText("ƒ/2.8").assertIsDisplayed()
            compose.onNodeWithText("CLASSIC CHROME").assertIsDisplayed()
            val zoom = compose.onNodeWithContentDescription(s(R.string.content_photo_preview))
            zoom.performTouchInput { doubleClick() }
            zoom.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "100%"))
            hub.received.value = ReceivedPhoto(photo.copy(sha256 = "next", original = "NEXT.JPG"), SystemClock.elapsedRealtime())
            compose.onNodeWithText("EXPOSURE.JPG").assertIsDisplayed()
            compose.onNodeWithText("NEXT.JPG").assertDoesNotExist()
            compose.onNodeWithContentDescription(s(R.string.action_close_preview)).performClick()
            compose.waitForIdle()
            compose.onNodeWithText("NEXT.JPG").assertIsDisplayed()
            compose.onNodeWithText(s(R.string.photo_fill)).assertIsDisplayed()
            hub.paused.value = true
            hub.state.value = hub.state.value.copy(transferIssue = "USB test")
            compose.onNodeWithText(s(R.string.monitor_issue_tasks, "USB test")).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.transfer_paused_resume)).assertIsDisplayed().performClick()
            compose.onNodeWithText(s(R.string.transfer_paused_resume)).assertDoesNotExist()
            compose.onNodeWithContentDescription(s(R.string.action_disconnect_connection)).performClick()
            compose.onNodeWithText(s(R.string.disconnect_tether_message)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.action_cancel)).performClick()
        } finally {
            hub.paused.value = false
            hub.progress.value = null
            hub.received.value = null
            hub.live.value = LiveFeed()
            hub.state.value = LinkState()
            app.prefs.edit { original }
            file.delete()
        }
    }

    @Test fun newCaptureUpdatesFullScreenAndMissingMetadataClearsPreviousShot() {
        val file = File.createTempFile("newshot", ".jpg", compose.activity.cacheDir)
        try {
            val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
            image.recycle()
            hub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, monitorSession = 33, photosOnly = true)
            for ((name, speed) in listOf("A.JPG" to "0.004", "B.JPG" to "0.001", "C.JPG" to null)) {
                ExifInterface(file).apply {
                    setAttribute(ExifInterface.TAG_EXPOSURE_TIME, speed)
                    saveAttributes()
                }
                val p = Photo(name, file.toUri().toString(), name, name, "", file.length(), 0, 0, 0, SOURCE_VERIFIED)
                hub.received.value = ReceivedPhoto(p, SystemClock.elapsedRealtime())
                try {
                    compose.waitUntil(5000) {
                        compose.onAllNodesWithContentDescription(s(R.string.live_review_description, name)).fetchSemanticsNodes().isNotEmpty()
                    }
                } catch (e: ComposeTimeoutException) {
                    throw AssertionError("Missing decoded preview of $name: ${compose.onRoot().printToString()}", e)
                }
                compose.onNodeWithText(name).assertIsDisplayed()
                if (speed == null) compose.onAllNodesWithText("—", useUnmergedTree = true).assertCountEquals(4)
                else compose.onNodeWithText(if (name == "A.JPG") "1/250 s" else "1/1000 s").assertIsDisplayed()
                if (name != "A.JPG") compose.onNodeWithText("1/250 s").assertDoesNotExist()
            }
        } finally {
            hub.received.value = null
            hub.state.value = LinkState()
            file.delete()
        }
    }

    @Test fun closingNeverInvitesUnplugOrReconnectBeforeSessionEnds() {
        val states = hub.state
        try {
            states.value = LinkState(Phase.CLOSING, message = s(R.string.usb_closing_do_not_unplug))
            compose.onNodeWithText(s(R.string.status_closing_title)).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.usb_closing_do_not_unplug), substring = true).assertIsDisplayed()
            compose.onNodeWithText(s(R.string.status_disconnected)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.connection_reconnect)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.connection_cancel)).assertDoesNotExist()
        } finally { states.value = LinkState() }
    }

    @Test fun onlyFreshDecodedFramesShowAsLiveAndLeavingTheScreenStopsPreview() {
        val appHub = hub
        val image = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
        val jpeg = ByteArrayOutputStream().apply { image.compress(Bitmap.CompressFormat.JPEG, 90, this) }.toByteArray()
        image.recycle()
        assertNull(decodeViewfinder(ByteArray(512)))
        assertEquals(300, decodeViewfinder(jpeg)?.width)
        try {
            appHub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, liveSupported = true)
            compose.onNodeWithText(s(R.string.status_obtaining_live)).assertIsDisplayed()
            assertTrue(appHub.monitoring.value)
            appHub.live.value = LiveFeed(jpeg, SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription(s(R.string.live_view_description)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(s(R.string.live_view)).assertIsDisplayed()
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).assertDoesNotExist()
            val full = compose.onNodeWithContentDescription(s(R.string.live_view_description)).fetchSemanticsNode().boundsInRoot
            assertTrue(full.width > full.height)
            compose.onNodeWithContentDescription(s(R.string.live_view_description)).performClick()
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).assertIsDisplayed()
            val area = compose.onNodeWithContentDescription(s(R.string.live_view_description)).fetchSemanticsNode().boundsInRoot
            val label = compose.onNodeWithText(s(R.string.live_view)).fetchSemanticsNode().boundsInRoot
            assertTrue(area.width < full.width && area.right <= label.left)
            compose.onNodeWithContentDescription(s(R.string.live_view_description)).performClick()
            compose.onNodeWithContentDescription(s(R.string.action_more_tools)).assertDoesNotExist()
            assertEquals(full, compose.onNodeWithContentDescription(s(R.string.live_view_description)).fetchSemanticsNode().boundsInRoot)
            appHub.live.value = LiveFeed(issue = s(R.string.live_not_refreshed))
            compose.onNodeWithContentDescription(s(R.string.live_view_description)).assertDoesNotExist()
            compose.onNodeWithText(s(R.string.live_not_refreshed), substring = true).assertIsDisplayed()
            val before = appHub.previewAttempt.value
            compose.onNodeWithText(s(R.string.action_retry_live)).performClick()
            assertEquals(before + 1, appHub.previewAttempt.value)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            assertFalse(appHub.monitoring.value)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithContentDescription(s(R.string.tab_camera)).performClick()
            compose.waitForIdle()
            assertFalse(appHub.monitoring.value)
            compose.onNodeWithText(s(R.string.back_to_monitor)).performClick()
            compose.waitForIdle()
            assertTrue(appHub.monitoring.value)
            val detached = s(R.string.usb_detached_check_cable)
            appHub.state.value = LinkState(message = detached)
            compose.onNodeWithText(s(R.string.status_disconnected)).assertIsDisplayed()
            compose.onNodeWithText(detached).assertIsDisplayed()
        } finally {
            appHub.state.value = LinkState()
            appHub.live.value = LiveFeed()
        }
    }

    @Test fun livePixelsAndSourceProgressRefreshWithoutOpeningControls() {
        val appHub = hub
        fun jpeg(color: Int): ByteArray {
            val image = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
            image.eraseColor(color)
            return ByteArrayOutputStream().use {
                check(image.compress(Bitmap.CompressFormat.JPEG, 90, it))
                image.recycle()
                it.toByteArray()
            }
        }
        try {
            appHub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, liveSupported = true)
            for (color in listOf(Color.RED, Color.BLUE)) {
                appHub.live.value = LiveFeed(jpeg(color), SystemClock.elapsedRealtime())
                compose.waitUntil(5000) {
                    val frames = compose.onAllNodesWithContentDescription(s(R.string.live_view_description))
                    if (frames.fetchSemanticsNodes().isEmpty()) return@waitUntil false
                    val bitmap = frames[0].captureToImage().asAndroidBitmap()
                    val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                    if (color == Color.RED) Color.red(pixel) > 240 else Color.blue(pixel) > 240
                }
                compose.onNodeWithContentDescription(s(R.string.action_more_tools)).assertDoesNotExist()
            }
            val p = Progress("check", "BURST.RAF", TransferStage.SOURCE, 1024, 4096, 1_000_000)
            appHub.progress.value = p
            compose.onNodeWithContentDescription(s(R.string.live_view_description)).assertDoesNotExist()
            compose.onNodeWithText("25%", substring = true).assertIsDisplayed()
            appHub.progress.value = p.copy(bytes = 3072)
            compose.onNodeWithText("75%", substring = true).assertIsDisplayed()
            compose.onNodeWithText("25%", substring = true).assertDoesNotExist()
        } finally {
            appHub.state.value = LinkState()
            appHub.live.value = LiveFeed()
            appHub.progress.value = null
        }
    }
}
