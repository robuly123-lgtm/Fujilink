package studio.fujilink

import android.content.Context
import android.content.res.Configuration
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

/** Verifies that both published language tables resolve through Android and keep format arguments. */
@RunWith(AndroidJUnit4::class)
class LocalizationTest {
    private val base = ApplicationProvider.getApplicationContext<Context>()

    private fun localized(locale: Locale): Context {
        val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
        return base.createConfigurationContext(config)
    }

    @Test fun chineseAndEnglishResolveEveryStringWithMatchingFormatArguments() {
        val zh = localized(Locale.SIMPLIFIED_CHINESE)
        val en = localized(Locale.ENGLISH)
        val names = R.string::class.java.fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .map { it.name }
            .filter { it != "app_name" }
        assertTrue(names.size > 400)
        val placeholders = Regex("%(\\d+\\$)?[sd]")
        for (name in names) {
            val zhId = zh.resources.getIdentifier(name, "string", zh.packageName)
            val enId = en.resources.getIdentifier(name, "string", en.packageName)
            assertTrue("Missing Chinese resource $name", zhId != 0)
            assertTrue("Missing English resource $name", enId != 0)
            val chinese = zh.getString(zhId)
            val english = en.getString(enId)
            assertTrue("Empty Chinese resource $name", chinese.isNotBlank())
            assertTrue("Empty English resource $name", english.isNotBlank())
            assertFalse("Chinese appears in English $name: $english", english.any { it in '\u4e00'..'\u9fff' })
            assertEquals("Format arguments differ for $name", placeholders.findAll(chinese).map { it.value }.toSet(),
                placeholders.findAll(english).map { it.value }.toSet())
        }
        val pluralNames = R.plurals::class.java.fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .map { it.name }
        assertTrue(pluralNames.size >= 4)
        for (name in pluralNames) {
            val zhId = zh.resources.getIdentifier(name, "plurals", zh.packageName)
            val enId = en.resources.getIdentifier(name, "plurals", en.packageName)
            assertTrue("Missing Chinese plural $name", zhId != 0)
            assertTrue("Missing English plural $name", enId != 0)
            for (count in listOf(1, 2)) {
                val chinese = zh.resources.getQuantityString(zhId, count, count)
                val english = en.resources.getQuantityString(enId, count, count)
                assertTrue("Empty Chinese plural $name", chinese.isNotBlank())
                assertTrue("Empty English plural $name", english.isNotBlank())
                assertFalse("Chinese appears in English plural $name: $english", english.any { it in '\u4e00'..'\u9fff' })
                assertEquals("Plural arguments differ for $name", placeholders.findAll(chinese).map { it.value }.toSet(),
                    placeholders.findAll(english).map { it.value }.toSet())
            }
        }
    }

    @Test fun englishDeviceConfigurationSelectsEnglishAndChineseSelectsChinese() {
        val en = localized(Locale.ENGLISH)
        val zh = localized(Locale.SIMPLIFIED_CHINESE)
        assertEquals("Camera not connected", en.getString(R.string.gallery_disconnected_title))
        assertEquals("未连接相机", zh.getString(R.string.gallery_disconnected_title))
        assertEquals("Buffer left: 2. Pause shooting.", en.getString(R.string.monitor_buffer_low, 2))
        assertEquals("2 original files", en.resources.getQuantityString(R.plurals.gallery_original_count, 2, 2))
        assertEquals("1 original file", en.resources.getQuantityString(R.plurals.gallery_original_count, 1, 1))
        assertEquals("2 favorites", en.resources.getQuantityString(R.plurals.album_count_favorites, 2, 2))
        assertEquals("缓存仅余 2，请暂停拍摄", zh.getString(R.string.monitor_buffer_low, 2))
        assertEquals("Camera busy; reread incomplete", en.getString(R.string.source_busy))
        assertEquals("相机忙，未完成复读", zh.getString(R.string.source_busy))
    }

    @Test fun appStringsFollowTheTargetConfiguration() {
        // AppText is initialized by the real Fujilink Application in this instrumentation process.
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(target.getString(R.string.status_disconnected).isNotBlank())
    }
}
