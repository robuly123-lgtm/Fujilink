package studio.fujilink.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import studio.fujilink.core.*

class Preferences(context: Context) {
    private val store = context.getSharedPreferences("fujilink", Context.MODE_PRIVATE)
    private inline fun <reified E : Enum<E>> choice(key: String, default: E): E =
        enumValues<E>().find { it.name == store.getString(key, null) } ?: default

    private val mutable = MutableStateFlow(
        Options(
            mode = choice("mode", Mode.READER),
            readerRule = choice("reader", Selection.UNSEEN),
            tetherRule = choice("tether", Selection.NEW),
            filter = choice("filter", Filter.ALL),
            auto = store.getBoolean("auto", true),
            useViewfinder = store.getBoolean("viewfinder", true),
            autoPreview = store.getBoolean("preview", true),
            vibrate = store.getBoolean("vibrate", false),
            readBackSource = store.getBoolean("readBack", true),
            folder = store.getString("folder", null)?.takeIf(::validFolder) ?: "Fujilink",
            forcePtp = store.getBoolean("ptp", false),
        )
    )
    val state = mutable.asStateFlow()

    @Synchronized fun edit(block: (Options) -> Options) {
        val next = block(mutable.value)
        require(validFolder(next.folder))
        store.edit().putString("mode", next.mode.name)
            .putString("reader", next.readerRule.name).putString("tether", next.tetherRule.name)
            .putString("filter", next.filter.name).putBoolean("auto", next.auto)
            .putBoolean("viewfinder", next.useViewfinder)
            .putBoolean("preview", next.autoPreview).putBoolean("vibrate", next.vibrate)
            .putBoolean("readBack", next.readBackSource).putString("folder", next.folder)
            .putBoolean("ptp", next.forcePtp).apply()
        mutable.value = next
    }
}
