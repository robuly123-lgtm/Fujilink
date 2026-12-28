package studio.fujilink

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import studio.fujilink.core.*
import studio.fujilink.data.Photo
import studio.fujilink.ui.decodeViewfinder
import studio.fujilink.usb.LiveFeed
import studio.fujilink.usb.ReceivedPhoto
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class NavigationTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val hub get() = (compose.activity.application as Fujilink).hub

    @Test fun launcherRequestsBothLandscapeDirectionsAndFitsConnectionControls() {
        hub.state.value = LinkState()
        compose.waitForIdle()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE, compose.activity.requestedOrientation)
        assertEquals(Configuration.ORIENTATION_LANDSCAPE, compose.activity.resources.configuration.orientation)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        assertTrue(root.width > root.height)
        for (label in listOf("未连接", "请用 USB-C 数据线连接 X-T5 并开机")) {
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
            compose.onNodeWithContentDescription("更多功能").performClick()
            compose.onNodeWithText(text).performScrollTo().performClick()
            compose.waitForIdle()
        }
        compose.onNodeWithText("未连接").assertIsDisplayed()
        compose.onNodeWithText("软件设置").assertDoesNotExist()
        compose.onNodeWithText("传输任务").assertDoesNotExist()
        compose.onNodeWithText("联机拍摄").assertDoesNotExist()
        compose.onNodeWithText("X-T5 连接指南").assertDoesNotExist()
        tap("未连接")
        compose.onNodeWithText("OTG", substring = true).assertIsDisplayed()
        page("X-T5 连接指南")
        compose.onNodeWithText("相机无需安装软件或刷机", substring = true).assertIsDisplayed()
        compose.onNodeWithText("启用 USB 通信").assertIsDisplayed()
        compose.onNodeWithContentDescription("返回").performClick()
        page("连接与传输")
        compose.onNodeWithText("联机拍摄").assertIsDisplayed()
        tap("返回监看")
        compose.onNodeWithText("未连接").assertIsDisplayed()
        page("相机图库")
        compose.onNodeWithText("未连接相机").assertIsDisplayed()
        page("传输任务")
        compose.onNodeWithText("没有传输任务").assertIsDisplayed()
        page("本地相册")
        compose.onNodeWithText("还没有导入照片").assertIsDisplayed()
        compose.onNodeWithContentDescription("仅收藏").performClick()
        compose.onNodeWithText("暂无收藏").assertIsDisplayed()
        tap("查看全部")
        compose.onNodeWithText("还没有导入照片").assertIsDisplayed()
        page("软件设置")
        compose.onNodeWithText("传输通知").assertExists()
        compose.onNodeWithText("额外复读相机源文件").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("USB 诊断").performScrollTo().performClick()
        compose.onNodeWithText("导出脱敏日志").performScrollTo().assertIsDisplayed()
    }

    @Test fun compactSettingsKeepFullRowsTappableAndConsentVisible() {
        val app = compose.activity.application as Fujilink
        val original = app.prefs.state.value
        try {
            app.hub.state.value = LinkState()
            compose.onNodeWithContentDescription("更多功能").performClick()
            compose.onNodeWithText("软件设置").performScrollTo().performClick()
            val row = compose.onNodeWithText("额外复读相机源文件").performScrollTo().assertIsDisplayed()
            row.performClick()
            compose.waitForIdle()
            assertEquals(!original.readBackSource, app.prefs.state.value.readBackSource)
            row.performClick()
            compose.waitForIdle()
            assertEquals(original.readBackSource, app.prefs.state.value.readBackSource)
            compose.onNodeWithText("返回监看").performClick()
            app.hub.state.value = LinkState(Phase.CONFIRM)
            compose.onNodeWithText("联机可能不写卡").assertIsDisplayed()
            compose.onNodeWithText("已选 AUTO，开始监看").assertIsDisplayed()
            compose.onNodeWithText("X-T5 取景与写卡选项").performScrollTo().performClick()
            compose.onNodeWithText("请求机身同时记录 RAW + JPEG").performScrollTo().performClick()
            compose.onNodeWithText("应用请求并连接").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("取消").assertIsDisplayed().performClick()
        } finally {
            app.prefs.edit { original }
            app.hub.state.value = LinkState()
        }
    }

    @Test fun monitorExplainsPermissionsModesAndRecoveryWithoutTransientNotices() {
        val states = hub.state
        try {
            states.value = LinkState(Phase.PERMISSION)
            compose.onNodeWithText("等待 USB 授权").assertIsDisplayed()
            val reason = "未获得 USB 授权，请重试并选择「允许」"
            states.value = LinkState(Phase.ERROR, message = reason)
            compose.onNodeWithText("连接异常").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(6000)
            compose.onNodeWithText(reason).assertIsDisplayed()
            compose.onNodeWithText("重新连接").assertIsDisplayed()
            states.value = LinkState(Phase.RECONNECTING, message = "正在重连 · 1/3", reason = "PTP 接口被占用")
            compose.onNodeWithText("正在重连 · 1/3").assertIsDisplayed()
            compose.onNodeWithText("PTP 接口被占用").assertIsDisplayed()
            states.value = LinkState(Phase.READY, sessionMode = Mode.READER)
            compose.onNodeWithText("读卡模式没有实时取景", substring = true).assertIsDisplayed()
            states.value = states.value.copy(transferIssue = NoSpace().detail)
            compose.onNodeWithText(NoSpace().detail, substring = true).assertIsDisplayed()
            states.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, reason = "机身未提供实时取景存储区")
            compose.onNodeWithText("机身未提供实时取景存储区", substring = true).assertIsDisplayed()
            compose.onNodeWithText("重试取景").assertDoesNotExist()
        } finally { states.value = LinkState() }
    }

    @Test fun reviewHasFilenameAndReturnsToLiveThenClearsOnDisconnect() {
        val appHub = hub
        val file = File.createTempFile("review", ".jpg", compose.activity.cacheDir)
        try {
            val image = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
            file.outputStream().use { check(image.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
            image.recycle()
            val saved = Photo("review", file.toUri().toString(), "REVIEW.JPG", "REVIEW.JPG", "",
                file.length(), 0, 0, 0, "源文件复读一致")
            assertTrue((compose.activity.application as Fujilink).prefs.state.value.autoPreview)
            appHub.state.value = LinkState(Phase.READY, sessionMode = Mode.TETHER, liveSupported = true)
            compose.onNodeWithText("正在获取取景画面").assertIsDisplayed()
            appHub.received.value = ReceivedPhoto(saved, SystemClock.elapsedRealtime())
            compose.onNodeWithText("原图已校验").assertIsDisplayed()
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription("拍后预览：REVIEW.JPG").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("REVIEW.JPG").assertIsDisplayed()
            compose.onNodeWithText("实时取景").assertDoesNotExist()
            appHub.received.value = ReceivedPhoto(saved.copy(sha256 = "second", original = "SECOND.JPG",
                sourceCheck = "相机忙，未完成复读"),
                SystemClock.elapsedRealtime())
            compose.onNodeWithText("SECOND.JPG").assertIsDisplayed()
            compose.onNodeWithText("落盘已校验").assertIsDisplayed()
            compose.onNodeWithText("相机忙，未完成复读").assertIsDisplayed()
            compose.onNodeWithText("原图已校验").assertDoesNotExist()
            compose.onNodeWithText("REVIEW.JPG").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(3000)
            appHub.live.value = LiveFeed(file.readBytes(), SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithText("实时取景").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("SECOND.JPG").assertDoesNotExist()
            appHub.state.value = LinkState()
            compose.onNodeWithText("未连接").assertIsDisplayed()
            compose.onNodeWithText("原图已校验").assertDoesNotExist()
            compose.onNodeWithContentDescription("X-T5 实时取景").assertDoesNotExist()
        } finally {
            appHub.received.value = null
            appHub.live.value = LiveFeed()
            appHub.state.value = LinkState()
            file.delete()
        }
    }

    @Test fun defaultConsentNeverEnablesPreferenceWritesWithoutAnExtraConfirmation() {
        val states = hub.state
        try {
            states.value = LinkState(Phase.CONFIRM)
            compose.onNodeWithText("联机可能不写卡", substring = true).assertIsDisplayed()
            compose.onNodeWithText("已选 AUTO，开始监看").assertIsEnabled()
            val cleanup = compose.onNodeWithText("连续取景：允许清除本次临时预览")
            cleanup.performScrollTo().assertIsOff().performClick().assertIsOn()
            compose.onNodeWithText("X-T5 取景与写卡选项").performScrollTo().performClick()
            compose.onNodeWithText("请求实时取景").performScrollTo().performClick()
            cleanup.assertDoesNotExist()
            compose.onNodeWithText("已选 AUTO，仅收照片").assertIsEnabled()
            compose.onNodeWithText("请求机身优先，保留实体快门").performScrollTo().performClick()
            compose.onNodeWithText("应用请求并连接").assertIsNotEnabled()
            compose.onNodeWithText("我已选择 AUTO 并确认修改设置").performScrollTo().performClick()
            compose.onNodeWithText("应用请求并连接").assertIsEnabled()
            compose.onNodeWithText("请求机身同时记录 RAW + JPEG").performScrollTo().performClick()
            compose.onNodeWithText("应用请求并连接").assertIsNotEnabled()
            compose.onNodeWithText("取消").performClick()
            compose.onNodeWithText("未连接").assertIsDisplayed()
            states.value = LinkState(Phase.CONFIRM)
            cleanup.performScrollTo().assertIsOff()
        } finally { states.value = LinkState() }
    }

    @Test fun closingNeverInvitesUnplugOrReconnectBeforeSessionEnds() {
        val states = hub.state
        try {
            states.value = LinkState(Phase.CLOSING, message = "正在关闭 USB 会话，请勿拔线")
            compose.onNodeWithText("正在断开").assertIsDisplayed()
            compose.onNodeWithText("请勿拔线", substring = true).assertIsDisplayed()
            compose.onNodeWithText("未连接").assertDoesNotExist()
            compose.onNodeWithText("重新连接").assertDoesNotExist()
            compose.onNodeWithText("取消连接").assertDoesNotExist()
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
            compose.onNodeWithText("正在获取取景画面").assertIsDisplayed()
            assertTrue(appHub.monitoring.value)
            appHub.live.value = LiveFeed(jpeg, SystemClock.elapsedRealtime())
            compose.waitUntil(5000) {
                compose.onAllNodesWithContentDescription("X-T5 实时取景").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("实时取景").assertIsDisplayed()
            compose.onNodeWithContentDescription("更多功能").assertDoesNotExist()
            val full = compose.onNodeWithContentDescription("X-T5 实时取景").fetchSemanticsNode().boundsInRoot
            assertTrue(full.width > full.height)
            compose.onNodeWithContentDescription("X-T5 实时取景").performClick()
            compose.onNodeWithContentDescription("更多功能").assertIsDisplayed()
            val area = compose.onNodeWithContentDescription("X-T5 实时取景").fetchSemanticsNode().boundsInRoot
            val label = compose.onNodeWithText("实时取景").fetchSemanticsNode().boundsInRoot
            assertTrue(area.width < full.width && area.right <= label.left)
            compose.onNodeWithContentDescription("X-T5 实时取景").performClick()
            compose.onNodeWithContentDescription("更多功能").assertDoesNotExist()
            assertEquals(full, compose.onNodeWithContentDescription("X-T5 实时取景").fetchSemanticsNode().boundsInRoot)
            appHub.live.value = LiveFeed(issue = "取景画面未刷新")
            compose.onNodeWithContentDescription("X-T5 实时取景").assertDoesNotExist()
            compose.onNodeWithText("取景画面未刷新", substring = true).assertIsDisplayed()
            val before = appHub.previewAttempt.value
            compose.onNodeWithText("重试取景").performClick()
            assertEquals(before + 1, appHub.previewAttempt.value)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            assertFalse(appHub.monitoring.value)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithContentDescription("相机图库").performClick()
            compose.waitForIdle()
            assertFalse(appHub.monitoring.value)
            compose.onNodeWithText("返回监看").performClick()
            compose.waitForIdle()
            assertTrue(appHub.monitoring.value)
            appHub.state.value = LinkState(message = "相机已断开，队列已保留")
            compose.onNodeWithText("未连接").assertIsDisplayed()
            compose.onNodeWithText("相机已断开，队列已保留").assertIsDisplayed()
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
                    val frames = compose.onAllNodesWithContentDescription("X-T5 实时取景")
                    if (frames.fetchSemanticsNodes().isEmpty()) return@waitUntil false
                    val bitmap = frames[0].captureToImage().asAndroidBitmap()
                    val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                    if (color == Color.RED) Color.red(pixel) > 240 else Color.blue(pixel) > 240
                }
                compose.onNodeWithContentDescription("更多功能").assertDoesNotExist()
            }
            val p = Progress("check", "BURST.RAF", TransferStage.SOURCE, 1024, 4096, 1_000_000)
            appHub.progress.value = p
            compose.onNodeWithContentDescription("X-T5 实时取景").assertDoesNotExist()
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
